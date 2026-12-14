# Lawnchair Widget Corner (8dp)

将 Lawnchair 启动器（支持 `app.lawnchair.play` / `app.lawnchair` / `app.lawnchair.nightly`）中的所有桌面小部件圆角强制统一为 **8dp** 的轻量级 LSPosed 模块。

## 功能特性

- **外层与内层轮廓统一裁剪**：自动接管 `AppWidgetHostView` 与子视图 `ViewOutlineProvider`，将小部件外框统一裁剪为 `8dp`。
- **矢量背景降维改写**：自动识别 `GradientDrawable`（含嵌套 `LayerDrawable` / `RippleDrawable` / `DrawableWrapper`），将 `16dp`～`28dp` 大圆角改写为 `8dp`，并保留分栏拼接直边与圆形控制按钮。
- **硬编码点九图与位图四角修补**：针对米家等第三方应用烘焙了透明大圆角的 `.9.png`（`NinePatchDrawable`）或位图卡片底板，按卡片原色抗锯齿补齐至 `8dp`，不破坏文字、图标与照片小部件。
- **零反射混淆兼容**：仅 Hook 系统框架层 `android.appwidget.AppWidgetHostView`，不受 Play 商店版 Lawnchair 混淆与版本升级影响。

## 使用方法

1. 安装编译生成的 APK。
2. 打开 **LSPosed** 管理器，启用 **Lawnchair 小部件圆角统一** 模块，确认作用域勾选当前使用的 **Lawnchair**（如 `app.lawnchair.play`）。
3. 确保 Lawnchair **主屏幕设置 -> 主屏幕** 中的小部件圆角开关处于开启状态。
4. 强行停止一次 Lawnchair（或重启桌面）即可生效。

## 自定义圆角数值

如需改为其他 `dp` 值，修改 `app/src/main/java/io/github/linerfwz/lawnchaircorner/HookEntry.kt` 顶部的 `TARGET_RADIUS_DP` 常量并重新触发 GitHub Actions 编译即可。
