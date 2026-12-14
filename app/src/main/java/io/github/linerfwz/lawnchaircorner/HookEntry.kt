package io.github.linerfwz.lawnchaircorner

import android.appwidget.AppWidgetHostView
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.DrawableContainer
import android.graphics.drawable.DrawableWrapper
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.NinePatchDrawable
import android.os.Build
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.Button
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.RemoteViews
import android.widget.TextView
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class HookEntry : IXposedHookLoadPackage {

    companion object {
        // 修改此处数值即可调整全局桌面小部件目标圆角（单位：dp）
        private const val TARGET_RADIUS_DP = 8f
        private const val CORNER_BOX_DP = 28f
        private const val MIN_BG_RATIO = 0.78f

        private val TARGET_PACKAGES = setOf(
            "app.lawnchair.play",
            "app.lawnchair",
            "app.lawnchair.nightly"
        )
    }

    private data class CornerPatch(val clipRect: Rect, val color: Int)

    private val hookedLayoutClasses = ConcurrentHashMap.newKeySet<Class<*>>()

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName !in TARGET_PACKAGES) return

        // 1. 动态定位 AppWidgetHostView 实际子类（LauncherAppWidgetHostView）的 onLayout，
        // 确保在 Lawnchair 自带的 enforceRoundedCorners() 执行完毕后再覆写为 8dp
        XposedBridge.hookAllConstructors(
            AppWidgetHostView::class.java,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val hostView = param.thisObject as? AppWidgetHostView ?: return
                    hookConcreteOnLayout(hostView.javaClass)
                }
            }
        )

        // 2. 监听 RemoteViews 实时刷新（如温湿度更新、切歌时不触发重新布局的原地刷新）
        XposedHelpers.findAndHookMethod(
            AppWidgetHostView::class.java,
            "updateAppWidget",
            RemoteViews::class.java,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val hostView = param.thisObject as? AppWidgetHostView ?: return
                    if (hostView.width > 0 && hostView.height > 0) {
                        applyUnifiedCorners(hostView)
                    } else {
                        hostView.post { applyUnifiedCorners(hostView) }
                    }
                }
            }
        )
    }

    private fun hookConcreteOnLayout(startClass: Class<*>) {
        val onLayoutMethod = findMostDerivedOnLayout(startClass) ?: return
        if (!hookedLayoutClasses.add(onLayoutMethod.declaringClass)) return

        XposedBridge.hookMethod(
            onLayoutMethod,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val hostView = param.thisObject as? AppWidgetHostView ?: return
                    applyUnifiedCorners(hostView)
                }
            }
        )
    }

    private fun findMostDerivedOnLayout(startClass: Class<*>): Method? {
        var cls: Class<*>? = startClass
        while (cls != null && View::class.java.isAssignableFrom(cls)) {
            try {
                return cls.getDeclaredMethod(
                    "onLayout",
                    Boolean::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType
                )
            } catch (_: NoSuchMethodException) {
                cls = cls.superclass
            }
        }
        return null
    }

    private fun applyUnifiedCorners(hostView: AppWidgetHostView) {
        if (hostView.width <= 0 || hostView.height <= 0 || hostView.childCount == 0) return

        val dm = hostView.resources.displayMetrics
        val radiusPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, TARGET_RADIUS_DP, dm)
        val cornerBoxPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, CORNER_BOX_DP, dm)

        val root = hostView.getChildAt(0) ?: return
        val contentW = if (root.width > 0) root.width else hostView.width
        val contentH = if (root.height > 0) root.height else hostView.height
        if (contentW <= 0 || contentH <= 0) return

        // 先改写内部大圆角背景与内部裁剪轮廓，再统一外层宿主 Outline 裁剪
        processViewHierarchy(root, contentW, contentH, radiusPx, cornerBoxPx)

        val currentProvider = hostView.outlineProvider
        if (currentProvider is FixedWidgetOutlineProvider) {
            currentProvider.radiusPx = radiusPx
        } else {
            hostView.outlineProvider = FixedWidgetOutlineProvider(
                delegate = currentProvider,
                radiusPx = radiusPx,
                isHostView = true
            )
        }
        hostView.clipToOutline = true
        hostView.invalidateOutline()
    }

    private fun processViewHierarchy(
        view: View,
        contentW: Int,
        contentH: Int,
        radiusPx: Float,
        cornerBoxPx: Float
    ) {
        if (view.visibility != View.VISIBLE || view.width <= 0 || view.height <= 0) return

        val spansW = view.width >= contentW * MIN_BG_RATIO
        val spansH = view.height >= contentH * MIN_BG_RATIO
        val isFullCard = (spansW && spansH) || view.id == android.R.id.background
        val isEdgePanel = spansW || spansH

        if (isFullCard && view !is TextView && view !is Button && view !is ImageButton) {
            view.background?.let { bg ->
                val replaced = rewriteDrawable(bg, view, view.width, view.height, radiusPx, cornerBoxPx, fullCard = true)
                if (replaced != null && replaced !== bg) {
                    view.background = replaced
                }
            }
            if (view is ImageView) {
                view.drawable?.let { fg ->
                    val replaced = rewriteDrawable(fg, view, view.width, view.height, radiusPx, cornerBoxPx, fullCard = true)
                    if (replaced != null && replaced !== fg) {
                        view.setImageDrawable(replaced)
                    }
                }
            }
            if (view.clipToOutline) {
                val curOp = view.outlineProvider
                if (curOp is FixedWidgetOutlineProvider) {
                    curOp.radiusPx = radiusPx
                } else if (curOp != null) {
                    view.outlineProvider = FixedWidgetOutlineProvider(
                        delegate = curOp,
                        radiusPx = radiusPx,
                        isHostView = false
                    )
                }
                view.invalidateOutline()
            }
        } else if (isEdgePanel && view !is TextView && view !is Button && view !is ImageButton) {
            // 处理分栏卡片（如左封面 + 右控制栏、顶部标题栏）的非对称 GradientDrawable
            view.background?.let { bg ->
                rewriteDrawable(bg, view, view.width, view.height, radiusPx, cornerBoxPx, fullCard = false)
            }
            if (view.clipToOutline) {
                view.invalidateOutline()
            }
        }

        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                view.getChildAt(i)?.let { child ->
                    processViewHierarchy(child, contentW, contentH, radiusPx, cornerBoxPx)
                }
            }
        }
    }

    private fun rewriteDrawable(
        drawable: Drawable,
        ownerView: View,
        viewW: Int,
        viewH: Int,
        radiusPx: Float,
        cornerBoxPx: Float,
        fullCard: Boolean
    ): Drawable? {
        if (drawable is PatchedBitmapDrawable) {
            val srcNinePatch = drawable.sourceNinePatch
            if (srcNinePatch != null && (drawable.renderedW != viewW || drawable.renderedH != viewH)) {
                return patchNinePatch(srcNinePatch, ownerView, viewW, viewH, radiusPx, cornerBoxPx) ?: drawable
            }
            return drawable
        }

        when (drawable) {
            is GradientDrawable -> {
                if (drawable.shape != GradientDrawable.RECTANGLE) return drawable
                val radii = runCatching { drawable.cornerRadii }.getOrNull()

                if (!fullCard) {
                    if (radii != null && radii.any { it > radiusPx }) {
                        val mutated = drawable.mutate() as GradientDrawable
                        mutated.cornerRadii = FloatArray(radii.size) { i -> min(radii[i], radiusPx) }
                        return mutated
                    }
                    return drawable
                }

                // 跳过 1x1 刻意设计为纯正圆形的快捷开关小部件
                val minDim = min(viewW, viewH).toFloat()
                val isNearlySquare = abs(viewW - viewH) < minDim * 0.15f
                val effectiveRadius = radii?.minOrNull() ?: drawable.cornerRadius
                if (isNearlySquare && minDim > 0f && effectiveRadius >= minDim * 0.45f) {
                    return drawable
                }

                val mutated = drawable.mutate() as GradientDrawable
                if (radii != null && radii.any { it == 0f } && radii.any { it > 0f }) {
                    mutated.cornerRadii = FloatArray(radii.size) { i ->
                        if (radii[i] > 0f) radiusPx else 0f
                    }
                } else {
                    mutated.cornerRadius = radiusPx
                }
                return mutated
            }

            is DrawableWrapper -> {
                val inner = drawable.drawable ?: return drawable
                val replaced = rewriteDrawable(inner, ownerView, viewW, viewH, radiusPx, cornerBoxPx, fullCard)
                if (replaced != null && replaced !== inner) {
                    val mutated = drawable.mutate() as DrawableWrapper
                    mutated.drawable = replaced
                    return mutated
                }
                return drawable
            }

            is LayerDrawable -> {
                val mutated = drawable.mutate() as LayerDrawable
                for (i in 0 until mutated.numberOfLayers) {
                    val layer = mutated.getDrawable(i) ?: continue
                    val replaced = rewriteDrawable(layer, ownerView, viewW, viewH, radiusPx, cornerBoxPx, fullCard)
                    if (replaced != null && replaced !== layer) {
                        mutated.setDrawable(i, replaced)
                    }
                }
                return mutated
            }

            is DrawableContainer -> {
                val state = drawable.constantState as? DrawableContainer.DrawableContainerState
                if (state != null) {
                    for (i in 0 until state.childCount) {
                        val child = state.getChild(i) ?: continue
                        rewriteDrawable(child, ownerView, viewW, viewH, radiusPx, cornerBoxPx, fullCard)
                    }
                }
                return drawable
            }

            is BitmapDrawable -> {
                if (!fullCard) return drawable
                val patched = patchCardBitmap(
                    srcBitmap = drawable.bitmap,
                    viewW = viewW,
                    viewH = viewH,
                    radiusPx = radiusPx,
                    cornerBoxPx = cornerBoxPx,
                    canMutateInPlace = false
                ) ?: return drawable
                return PatchedBitmapDrawable(
                    res = ownerView.resources,
                    bitmap = patched,
                    radiusPx = radiusPx
                )
            }

            is NinePatchDrawable -> {
                if (!fullCard) return drawable
                return patchNinePatch(drawable, ownerView, viewW, viewH, radiusPx, cornerBoxPx) ?: drawable
            }
        }
        return drawable
    }

    private fun patchNinePatch(
        npd: NinePatchDrawable,
        ownerView: View,
        viewW: Int,
        viewH: Int,
        radiusPx: Float,
        cornerBoxPx: Float
    ): PatchedBitmapDrawable? {
        if (viewW < 24 || viewH < 24) return null
        val res = ownerView.resources
        val isTintedIv = ownerView is ImageView &&
            (ownerView.imageTintList != null || ownerView.colorFilter != null)
        val raw = (if (isTintedIv) npd.constantState?.newDrawable(res) else null) ?: npd.mutate()

        val pad = Rect()
        val hasPad = npd.getPadding(pad)

        val rendered = Bitmap.createBitmap(viewW, viewH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(rendered)
        val oldBounds = Rect(raw.bounds)
        raw.setBounds(0, 0, viewW, viewH)
        raw.draw(canvas)
        raw.bounds = oldBounds

        val patched = patchCardBitmap(
            srcBitmap = rendered,
            viewW = viewW,
            viewH = viewH,
            radiusPx = radiusPx,
            cornerBoxPx = cornerBoxPx,
            canMutateInPlace = true
        )
        if (patched == null) {
            rendered.recycle()
            return null
        }
        return PatchedBitmapDrawable(
            res = res,
            bitmap = patched,
            radiusPx = radiusPx,
            origPadding = if (hasPad) pad else null,
            sourceNinePatch = npd,
            renderedW = viewW,
            renderedH = viewH
        )
    }

    private fun patchCardBitmap(
        srcBitmap: Bitmap?,
        viewW: Int,
        viewH: Int,
        radiusPx: Float,
        cornerBoxPx: Float,
        canMutateInPlace: Boolean
    ): Bitmap? {
        if (srcBitmap == null || srcBitmap.isRecycled) return null
        val w = srcBitmap.width
        val h = srcBitmap.height
        if (w < 24 || h < 24 || viewW <= 0 || viewH <= 0) return null

        val isHardware = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            srcBitmap.config == Bitmap.Config.HARDWARE
        val readable = if (isHardware) {
            runCatching { srcBitmap.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull() ?: return null
        } else {
            srcBitmap
        }

        try {
            val midX = w / 2
            val midY = h / 2
            var maxMidAlpha = 0
            for (i in 0 until 5) {
                val sx = (w * (i + 1)) / 6
                val sy = (h * (i + 1)) / 6
                maxMidAlpha = max(maxMidAlpha, Color.alpha(readable.getPixel(sx, midY)))
                maxMidAlpha = max(maxMidAlpha, Color.alpha(readable.getPixel(midX, sy)))
            }
            if (maxMidAlpha < 40) return null
            val edgeAlpha = (maxMidAlpha * 0.55f).toInt().coerceAtLeast(40)

            var cardLeft = 0
            while (cardLeft < midX && Color.alpha(readable.getPixel(cardLeft, midY)) < edgeAlpha) cardLeft++
            var cardRight = w - 1
            while (cardRight > midX && Color.alpha(readable.getPixel(cardRight, midY)) < edgeAlpha) cardRight--
            var cardTop = 0
            while (cardTop < midY && Color.alpha(readable.getPixel(midX, cardTop)) < edgeAlpha) cardTop++
            var cardBottom = h - 1
            while (cardBottom > midY && Color.alpha(readable.getPixel(midX, cardBottom)) < edgeAlpha) cardBottom--

            val cardW = cardRight - cardLeft + 1
            val cardH = cardBottom - cardTop + 1
            if (cardW < 20 || cardH < 20) return null

            val scaleX = w.toFloat() / viewW.toFloat()
            val scaleY = h.toFloat() / viewH.toFloat()
            val bmpRadiusX = radiusPx * scaleX
            val bmpRadiusY = radiusPx * scaleY

            val boxW = (cornerBoxPx * scaleX).toInt().coerceIn(6, (cardW * 0.35f).toInt().coerceAtLeast(6))
            val boxH = (cornerBoxPx * scaleY).toInt().coerceIn(6, (cardH * 0.35f).toInt().coerceAtLeast(6))
            if (boxW <= bmpRadiusX.toInt() + 1 && boxH <= bmpRadiusY.toInt() + 1) return null

            // 探测点位于 8dp 圆弧以内、13dp 以上大圆弧以外：已是直角或 8dp 的位图直接跳过零拷贝
            val probeOffsetX = max(1, (bmpRadiusX * 0.42f).toInt())
            val probeOffsetY = max(1, (bmpRadiusY * 0.42f).toInt())

            val patches = ArrayList<CornerPatch>(4)

            fun inspectCorner(isLeft: Boolean, isTop: Boolean) {
                val probeX = if (isLeft) min(cardLeft + probeOffsetX, midX) else max(cardRight - probeOffsetX, midX)
                val probeY = if (isTop) min(cardTop + probeOffsetY, midY) else max(cardBottom - probeOffsetY, midY)
                if (Color.alpha(readable.getPixel(probeX, probeY)) >= edgeAlpha) return

                val outerX = if (isLeft) cardLeft else cardRight
                val outerY = if (isTop) cardTop else cardBottom
                val innerX = if (isLeft) cardLeft + boxW - 1 else cardRight - boxW + 1
                val innerY = if (isTop) cardTop + boxH - 1 else cardBottom - boxH + 1
                val insetX = if (isLeft) min(cardLeft + 3, innerX) else max(cardRight - 3, innerX)
                val insetY = if (isTop) min(cardTop + 3, innerY) else max(cardBottom - 3, innerY)
                val midBoxX = (outerX + innerX) / 2
                val midBoxY = (outerY + innerY) / 2

                val samples = intArrayOf(
                    readable.getPixel(innerX, insetY),
                    readable.getPixel(innerX, midBoxY),
                    readable.getPixel(innerX, innerY),
                    readable.getPixel(midBoxX, innerY),
                    readable.getPixel(insetX, innerY)
                )
                val ref = samples[0]
                if (Color.alpha(ref) < edgeAlpha) return
                for (i in 1 until samples.size) {
                    if (!isSimilarColor(ref, samples[i], 28)) return
                }

                val left = if (isLeft) cardLeft else cardRight - boxW + 1
                val top = if (isTop) cardTop else cardBottom - boxH + 1
                patches.add(CornerPatch(Rect(left, top, left + boxW, top + boxH), ref))
            }

            inspectCorner(isLeft = true, isTop = true)
            inspectCorner(isLeft = false, isTop = true)
            inspectCorner(isLeft = true, isTop = false)
            inspectCorner(isLeft = false, isTop = false)

            if (patches.isEmpty()) return null

            val outBitmap = if (canMutateInPlace && !isHardware && readable.isMutable) {
                readable
            } else {
                readable.copy(Bitmap.Config.ARGB_8888, true) ?: return null
            }

            val canvas = Canvas(outBitmap)
            val cardRectF = RectF(
                cardLeft.toFloat(),
                cardTop.toFloat(),
                (cardRight + 1).toFloat(),
                (cardBottom + 1).toFloat()
            )
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
            }

            for (patch in patches) {
                canvas.save()
                canvas.clipRect(patch.clipRect)
                canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
                paint.color = patch.color
                canvas.drawRoundRect(cardRectF, bmpRadiusX, bmpRadiusY, paint)
                canvas.restore()
            }
            return outBitmap
        } finally {
            if (isHardware && readable !== srcBitmap) {
                readable.recycle()
            }
        }
    }

    private fun isSimilarColor(c1: Int, c2: Int, tolerance: Int): Boolean {
        return abs(Color.alpha(c1) - Color.alpha(c2)) <= tolerance &&
            abs(Color.red(c1) - Color.red(c2)) <= tolerance &&
            abs(Color.green(c1) - Color.green(c2)) <= tolerance &&
            abs(Color.blue(c1) - Color.blue(c2)) <= tolerance
    }

    private class PatchedBitmapDrawable(
        res: Resources,
        bitmap: Bitmap,
        private val radiusPx: Float,
        private val origPadding: Rect? = null,
        val sourceNinePatch: NinePatchDrawable? = null,
        val renderedW: Int = 0,
        val renderedH: Int = 0
    ) : BitmapDrawable(res, bitmap) {
        override fun getPadding(padding: Rect): Boolean {
            if (origPadding != null) {
                padding.set(origPadding)
                return (origPadding.left or origPadding.top or origPadding.right or origPadding.bottom) != 0
            }
            return super.getPadding(padding)
        }

        override fun getOutline(outline: Outline) {
            if (!bounds.isEmpty) {
                outline.setRoundRect(bounds, radiusPx)
                outline.alpha = 1.0f
            } else {
                super.getOutline(outline)
            }
        }
    }

    private class FixedWidgetOutlineProvider(
        private val delegate: ViewOutlineProvider?,
        var radiusPx: Float,
        private val isHostView: Boolean
    ) : ViewOutlineProvider() {

        override fun getOutline(view: View, outline: Outline) {
            val rect = Rect()
            if (delegate != null && (!isHostView || delegate !== ViewOutlineProvider.BACKGROUND)) {
                runCatching { delegate?.getOutline(view, outline) }
                if (outline.getRect(rect) && !rect.isEmpty) {
                    outline.setRoundRect(rect, radiusPx)
                    return
                }
            }
            if (isHostView && view is ViewGroup && computeFallbackBounds(view, rect)) {
                outline.setRoundRect(rect, radiusPx)
            } else if (view.width > 0 && view.height > 0) {
                if (isHostView) {
                    outline.setRoundRect(
                        view.paddingLeft,
                        view.paddingTop,
                        view.width - view.paddingRight,
                        view.height - view.paddingBottom,
                        radiusPx
                    )
                } else {
                    outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
                }
            }
        }

        private fun computeFallbackBounds(hostView: ViewGroup, outRect: Rect): Boolean {
            val root = hostView.getChildAt(0) ?: return false
            if (root.width <= 0 || root.height <= 0) return false

            val bgView = root.findViewById<View>(android.R.id.background)
                ?.takeIf { it.visibility == View.VISIBLE && it.width > 0 && it.height > 0 }
                ?: findPrimaryBackgroundView(root, root.width, root.height)
                ?: root

            var x = 0
            var y = 0
            var cur: View? = bgView
            while (cur != null && cur !== hostView) {
                x += cur.left
                y += cur.top
                cur = cur.parent as? View
            }
            if (cur !== hostView) return false

            if (bgView === root && bgView.background == null) {
                outRect.set(
                    x + bgView.paddingLeft,
                    y + bgView.paddingTop,
                    x + bgView.width - bgView.paddingRight,
                    y + bgView.height - bgView.paddingBottom
                )
            } else {
                outRect.set(x, y, x + bgView.width, y + bgView.height)
            }
            return !outRect.isEmpty
        }

        private fun findPrimaryBackgroundView(view: View, rootW: Int, rootH: Int): View? {
            if (view.visibility != View.VISIBLE) return null
            val full = view.width >= rootW * MIN_BG_RATIO && view.height >= rootH * MIN_BG_RATIO
            if (full && (view.background != null || (view is ImageView && view.drawable != null))) {
                return view
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) {
                    val found = view.getChildAt(i)?.let { findPrimaryBackgroundView(it, rootW, rootH) }
                    if (found != null) return found
                }
            }
            return null
        }
    }
}
