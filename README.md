# Differangle

Fabric / Minecraft 26.2 多视角摄像机项目，使用 Kotlin 和 Java 25。画面渲染在客户端完成；CameraEntity 与 ScreenBlockEntity 由服务端世界持久化并同步。

当前实现 **Texture-first 核心层**：Camera 与 Screen 数据、独立视图/投影矩阵、刷新调度、帧缓存和 Blaze3D RenderTarget 资源管理。

当前已接入不透明/镂空/半透明地形、普通实体、方块实体、粒子、降雨/降雪和云，以及基础天空颜色与雾。新增内容的使用方式、限制和游戏内测试见[内容渲染说明](docs/render-content.md)。

## 方案选择

Texture 为每台摄像机保留颜色和深度缓存，多个屏幕可以共享。Embedded 每帧按屏幕绘制地形、实体、方块实体、粒子、雨雪和云，保留原版材质，使用独立摄像机深度和主世界遮挡检测。两种模式均支持 Sodium。Iris 光影后端仅用于 Texture，Embedded 使用基础渲染。见 [Embedded 接入说明](docs/embedded-native-content.md)和 [Sodium / Iris 兼容说明](docs/render-compatibility.md)。

实现与约束见[核心层实现说明](docs/core-implementation.md)。

摄像机和显示屏随世界保存，支持 UUID 绑定、右键设置和两点插值。带 NBT 的屏幕复制保留摄像机绑定，并生成新的屏幕 UUID。屏幕可切换为 Texture 镜子，录像可通过 `ReplayScreens` 写回屏幕状态。见[使用说明](docs/world-resources.md)和[镜子说明](docs/mirrors.md)。

网络媒体屏幕现已接入 Bilibili 普通投稿视频 URL、HTTP/HTTPS MP4 URL 和 PNG/JPEG 图片 URL，并提供声音开关、音量与距离衰减配置。视频使用外部依赖 WaterMedia 3 和 WaterMedia Binaries，覆盖 Windows x86-64、Linux x86-64/ARM64、macOS Intel/Apple Silicon；使用方式、依赖与限制见[网络媒体屏幕说明](docs/media-screens.md)。

Studio 主播扩展仅支持 Windows。观众只需安装基础模组及播放依赖。安装、开播和构建要求见 [Windows 直播说明](docs/studio.md)。

## 构建与测试

设置 `JAVA_HOME` 指向 JDK 25。将 `watermedia-3.0.6.jar` 放入根目录 `libs/`。也可以用 `-PwaterMediaJar=<路径>` 指定同版本 JAR。Binaries 3.0.4 优先使用 `libs/` 中的 JAR，缺少时从 Modrinth 下载。`libs/` 里的 JAR 不提交。

```powershell
.\gradlew.bat build
.\gradlew.bat test
# 可选：独立世界中的真实客户端/GPU 回归测试，不使用 run/saves
.\gradlew.bat -PcameraGameTest runCameraTest
```

首次构建需要联网下载依赖。产物在 `build/libs/`，测试报告在 `build/reports/tests/test/index.html`。Wrapper 固定使用 Gradle 9.6.1。
