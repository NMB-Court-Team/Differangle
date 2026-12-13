# 直播方案与 Windows 原型

## Windows 原型

1. 服务端和所有玩家安装同一次构建的 Differangle 基础模组。客户端按[网络媒体说明](media-screens.md#watermedia-依赖与-bilibili-解析)安装 WaterMedia 和 Binaries，直播声音需要 WaterMedia。
2. 主播额外安装 Differangle Studio。视频与画面共享需要 `ffmpeg.exe`，放在游戏目录的 `config/differangle/studio/` 下，或加入系统 `PATH`。窗口和桌面采集需要支持 `gfxcapture` 的版本，测试使用 FFmpeg 8.1.1。仅开麦无需 FFmpeg。
3. 管理员右键已启用的屏幕基座，打开“直播控制台”。选择本地视频、主屏幕或窗口，也可选“仅麦克风”。点击“输入设备”切换麦克风，核对来源后点“开始直播”。共享主屏幕会发送屏幕上的所有内容。
4. 关闭控制台后直播继续。再次打开可切换麦克风或结束直播，游戏内也可按 F8 结束。仅开麦时关闭麦克风即结束直播。文件播完、离开世界或基座卸载时自动结束。

视频文件可以带原声，窗口和桌面只采集画面。麦克风由 Java Sound 直接读取，发送端不回放自己的麦克风。接收端按基座的音量和衰减设置播放，未绑定音响时从基座发声。开播前需在基座设置中开启声音，并检查游戏的唱片机音量。

原型仅供小规模联调。每个主播同时使用一块屏幕，每块屏幕只接受一位主播。MC 服务端通过自定义包向跟踪基座区块的玩家转发 JPEG 画面和 PCM 音频。画面为 384 × 216，最高 12 帧/秒，超出包大小限制的帧会丢弃。网络拥塞或游戏卡顿可能造成音画偏移。原型尚未接入独立转发服务，暂不支持暂停、系统声音和 macOS 推流。

## 构建与验证

运行 `.\gradlew.bat build`，在 `build/libs/` 取基础模组和名称含 `Studio` 的扩展。用 `.\gradlew.bat runClient -Pstudio` 启动开发客户端。

在 Windows 上运行 `.\gradlew.bat runClient -PcameraGameTest -PstudioTest`。测试会生成本地视频，通过内置服务端转发到绑定了音响的屏幕，发送合成麦克风信号，再捕捉测试游戏窗口。截图保存在 `build/studio-gametest/screenshots/`。测试不打开实体麦克风。

## 确认的设计（未全部实现）

主播右键屏幕基座，在直播控制台选择本地视频、显示器或窗口，确认来源后开播。文件按播放进度发送，无需预先上传。麦克风可以单独开播，也可以和画面同时发送。原声与麦克风独立控制，默认关闭麦克风。主播无需配置推流地址或安装 OBS、Simple Voice Chat。

| 组件 | 职责 |
|---|---|
| Differangle | 服务端校验权限和屏幕绑定，观众端解码画面并通过[绑定音响](speakers.md)播放。观众无需录屏或麦克风权限。 |
| Differangle Studio | 主播安装的客户端扩展，负责选择来源、采集和编码。停止、断线或失去授权时释放采集设备。 |
| Differangle Relay | 独立部署的 WebRTC 转发服务。主播只发送一次，服务按订阅分发画面、原声和麦克风音轨。 |

本地视频由 FFmpeg 读取，编码与传输格式兼容时复用压缩数据。桌面和窗口优先使用硬件编码。采集程序由扩展管理。麦克风直接读取系统输入，默认不叠加语音增强。共享应用声音时需要排除游戏回放，无法隔离时默认静音。

| 主播平台 | 画面采集 | 声音采集 |
|---|---|---|
| Windows 10/11 | Windows Graphics Capture | WASAPI 输入与回环，按系统能力提供应用音频 |
| macOS 14 及以上，Intel 和 Apple Silicon | ScreenCaptureKit | AVAudioEngine 麦克风与 ScreenCaptureKit 系统音频，按需申请权限 |

Linux 首期仅接收。各平台仍需分别验证授权、硬件编码和长时间播放。全服跨维度收听需要独立于区块加载的订阅机制。
