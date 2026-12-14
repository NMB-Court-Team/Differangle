# Windows 直播

## 安装

服务端和观众安装同版本的 Differangle 基础模组。主播在 Windows 上额外安装同版本的 Differangle Studio。直播声音需要客户端安装 [WaterMedia 和 Binaries](media-screens.md#watermedia-依赖与-bilibili-解析)。观众无需安装采集组件。

主播把 `ffmpeg.exe` 放到游戏目录的 `config/differangle/studio/` 下，或加入系统 `PATH`。窗口和桌面采集需要支持 `gfxcapture` 的版本，测试使用 FFmpeg 8.1.1。仅开麦无需 FFmpeg。

## 开播

1. 管理员右键已启用的屏幕基座，打开“直播控制台”。需要扩音时，在基座设置中开启声音并[绑定音响](speakers.md)。未绑定音响时从基座中心播放。
2. 选择本地视频、显示器或窗口。只需扩音时点“仅麦克风”。点击“输入设备”切换麦克风。
3. 点“画质”选择分辨率和帧率。确认画面来源和要发送的声音，再点“开始直播”。关闭控制台后直播继续。
4. 直播期间可分别开关原声和麦克风，拖动滑块调整音量。暂停本地视频会同时暂停视频原声，已开启的麦克风继续发送。点击“继续播放”恢复。
5. 点“结束直播”或在游戏中按 F8 停止。视频播完、共享窗口关闭、基座卸载或停用、主播离开世界或失去权限时自动停止。仅开麦时关闭麦克风也会结束直播。

| 来源 | 发送范围 |
|---|---|
| 本地视频 | 按播放进度发送画面和原声，无需预先上传文件。 |
| 共享桌面 | 所选显示器的全部画面。开启系统声音后，发送本游戏进程及子进程以外的所有应用声音，包括其他显示器上的应用。 |
| 选择窗口 | 只共享所选窗口的画面。开启应用声音后，发送所属进程及子进程的声音，可能包括同一应用的其他窗口。共享当前游戏窗口时禁用应用声音。 |
| 麦克风 | Java Sound 直接采集所选设备。主播端不回放自己的麦克风。 |

桌面和窗口的声音默认关闭。采集程序通过 WASAPI 按进程选择声音，需 Windows 版本支持[进程回环采集](https://learn.microsoft.com/en-us/samples/microsoft/windows-classic-samples/applicationloopbackaudio-sample/)。采集失败时关闭该音轨，画面和麦克风继续发送。

Studio 在本机 `config/differangle/studio.properties` 保存画质、输入设备和音量。每次打开控制台准备新直播时，麦克风默认关闭。

## 传输限制

每个主播同时使用一块屏幕，每块屏幕只接受一位主播。MC 服务端通过自定义包向跟踪基座区块的玩家转发 JPEG 画面和 PCM 音频。观众的声音受基座音量、距离衰减和游戏唱片机音量控制。

画质可选 384 × 216 或 640 × 360（最高 20 帧/秒），以及 1280 × 720（最高 10 帧/秒）。超出分片上限的画面会丢弃。连续超限时直播停止，控制台会提示降低画质。网络拥塞和游戏卡顿会影响播放，当前适合小规模联调。

独立 WebRTC 转发服务、硬件视频编码和跨维度订阅尚未实现。

## 构建与验证

Windows 完整构建需要 Visual Studio C++ x64 工具和支持进程回环的 Windows SDK。运行 `.\gradlew.bat build` 后，`build/libs/` 包含基础模组和 Studio 扩展。只有 Studio 包含 Windows x64 声音采集程序。加 `-PwithoutLoopback` 可跳过原生编译，此时仍可使用视频原声和麦克风。

用 `.\gradlew.bat runClient -Pstudio` 启动主播开发客户端。用 `.\gradlew.bat runClient -PcameraGameTest -PstudioTest` 在独立世界验证直播。测试使用合成音频，只捕捉测试游戏窗口和测试进程声音，不开启实体麦克风。截图保存在 `build/studio-gametest/screenshots/`。
