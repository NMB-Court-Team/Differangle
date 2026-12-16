# 网络媒体屏幕设计与实施计划

## 范围

首期只支持三类网络内容：

1. Bilibili 普通投稿视频 URL，包括 `bilibili.com/video/BV...` 和 `b23.tv` 短链接。
2. 可由 FFmpeg 读取的 HTTP/HTTPS MP4 URL。
3. HTTP/HTTPS PNG、JPEG 图片 URL。WebP 将在 FFmpeg 图片解码接入后补充。

不嵌入浏览器，不执行网页 JavaScript。首期不保证直播、互动视频、DRM、地区限制内容和会员番剧可用。需要登录的 Bilibili 内容后续通过客户端本地 Cookie 支持；Cookie 不进入世界存档、方块 NBT 或网络同步。

## 总体结构

```text
ScreenBlockEntity / ScreenConfig（服务端持久化并同步）
                      │
                      ▼
              MediaRuntime（客户端）
                      │
        ┌─────────────┼──────────────┐
        │             │              │
   Bilibili URL     MP4 URL        图片 URL
        │             │              │
        └──────┬──────┘          HTTP 下载与检查
               ▼                     │
        WaterMedia MRL                │
       平台解析 / FFmpeg               │
          ┌────┴────┐                │
          │         │                │
       AWT 视频帧  OpenAL 声源          │
          │         │                │
          ▼         ▼                ▼
       DynamicTexture            静态纹理
               │                     │
               └──────────┬──────────┘
                          ▼
               CameraCompositor.surface
```

世界摄像机和媒体使用相同的最终屏幕合成路径。媒体不进入地形、实体或天气渲染流程，也不受 Texture/Embedded 摄像机模式影响。

## 持久化模型

`ScreenConfig.media` 保存公开、可同步的播放设置：

| 字段 | 默认值 | 说明 |
|---|---:|---|
| `sourceType` | `camera` | `camera`、`bilibili`、`video`、`image` |
| `sourceUrl` | 空 | 原始用户 URL；最长 2048 字符，只允许 HTTP/HTTPS |
| `playing` | `true` | 是否播放 |
| `loop` | `false` | 播放结束后是否循环 |
| `positionSeconds` | `0` | 同步用的播放基准位置 |
| `audioEnabled` | `true` | 是否产生声音 |
| `volume` | `1` | 增益 `0..4`，界面显示为 0～400% |
| `attenuation` | `linear` | `none` 或 `linear` |
| `audibleDistance` | `32` | 线性衰减的最大方块距离 |
| `maxVideoHeight` | `4320` | Bilibili 来源画质上限 |
| `fit` | `stretch` | `stretch` 拉伸填满，`fit` 等比适配 |

旧存档没有这些字段时按 `camera` 加载。媒体解析得到的临时地址、请求头、Cookie 和缓存路径只属于客户端内存或客户端私有配置。

当前提供以下管理命令：

```text
/differangle screen source <x> <y> <z> camera
/differangle screen source <x> <y> <z> bilibili <url>
/differangle screen source <x> <y> <z> video <url>
/differangle screen source <x> <y> <z> image <url>
/differangle screen audio <x> <y> <z> <enabled> <volume> <none|linear> <distance>
/differangle screen playback <x> <y> <z> <playing> <loop> <positionSeconds>
```

在显示屏设置顶部选择来源，左键切换到下一项，右键返回上一项。在“媒体与声音”页填写 URL 后点“应用”。已应用的视频可以直接播放、暂停、从头播放或切换循环。进度条显示当前位置与时长，点按或拖动后松开即可跳转。播放器读到时长后可以拖动进度条。直播等时长未知的来源只显示当前进度。

媒体纹理使用来源像素尺寸，视频超出纹理上限时等比缩小。可在“媒体与声音”页切换“拉伸填满”和“等比适配”，再点“应用”。等比适配保留完整画面，空余区域显示黑色。

[本地直播](studio.md)期间，顶部来源显示“本地”，结束后恢复原来源。媒体与本地直播共用屏幕尺寸、画面适配、声音开关、音量、衰减和最远听觉距离。直播期间也可以修改这些设置并点“应用”。

视频关闭循环时，播完自动暂停并黑屏，点击“重播”从头播放。管理员客户端读到时长后会同步给服务端，服务端据此保存结束状态。保存过的时长可以被后续上报覆盖：同一地址换了另一段内容时不必先清空来源。尚未同步时长时，各客户端在本地播放器播完后清空画面。

## WaterMedia 依赖与 Bilibili 解析

客户端播放视频需要安装 WaterMedia 3.0.6 和 [WaterMedia Binaries 3.0.4](https://modrinth.com/mod/watermedia-binaries/version/1SMre5UN)。缺少 WaterMedia 时客户端仍可启动，图片屏幕正常，视频和 Bilibili 屏幕保持空白，启动日志记录一条警告。专用服务端不需要安装这两个模组。Binaries 按当前系统提取并校验 FFmpeg 原生库，支持以下平台。

- Windows x86-64；
- Linux x86-64、ARM64；
- macOS x86-64、ARM64。

Windows 上的开发客户端使用项目的 `run` 作为 JVM 临时目录。并行运行其他客户端时，在启动器中为每个实例设置 `-Djava.io.tmpdir`，指向各自已存在且可写的目录。共享目录中的 DLL 被其他客户端占用时，WaterMedia 初始化 FFmpeg 会报 `AccessDeniedException`。

WaterMedia 的 `BiliBiliPlatform` 直接调用 Bilibili API，当前能解析普通投稿、分P、番剧、直播和 `b23.tv` 短链接，并生成带请求头的 DASH 视频/音频来源。Differangle 首期界面仍只承诺普通投稿 URL。WaterMedia 解析器取得：

- 标题、时长和直播标记；
- 不超过 `maxVideoHeight` 的最佳视频格式；
- 最佳兼容音频格式；
- 两个临时 URL 各自的 HTTP 请求头；
- 可用于恢复播放的时间信息。

解析或解码失败会记录可诊断状态并停止当前会话。MRL 自身带有效期和重新加载能力；正在播放的临时地址失效后能否无缝恢复仍需长时间回归。

公开内容不要求 Cookie。WaterMedia 支持在其客户端配置中设置 Bilibili Cookie；Cookie 不进入 Differangle 世界存档、方块 NBT 或网络同步。

## 解码与同步

当前使用 WaterMedia 的 JavaCPP/FFmpeg 播放器：

- 直连 MP4 和 Bilibili DASH 由同一套 WaterMedia 播放器管理；
- Bilibili DASH 使用独立视频和音频输入，共用一个播放时钟；
- WaterMedia 负责解码、音频时钟、丢帧、暂停、跳转与循环；
- 服务端保存基准进度和对应的世界 `gameTime`；客户端加入、换维度或重建播放器时据此计算当前目标进度；
- 客户端创建或重建播放器时按服务端时间定位一次；正常播放随后由 WaterMedia 音频时钟连续驱动，不用游戏刻周期性硬跳转；
- 暂停状态每 20 tick 检查一次 WaterMedia 时钟，偏差超过 100 毫秒时校正，使所有玩家在解码稳定后停在同一进度；
- 播放、暂停、循环、音量及同一来源内的跳转会原地更新 WaterMedia 会话；暂停时保留当前纹理，目标帧解码完成后再替换，因此屏幕不会因播放器重建而清空；
- 暂停和手动跳转会建立新的时间锚点；更换来源类型或 URL 时强制重置为 0 秒；
- Differangle 使用 WaterMedia 的 `AWTEngine` 取得软件帧；CPU 侧只保留一个可复用的最新帧缓冲，GPU 侧复用同一个 `NativeImage` 和纹理，只有分辨率变化或会话关闭时才销毁并重建资源；
- 已禁用 WaterMedia 的 FFmpeg 硬件解码。实测 CUDA 路径会在约 33,520 个视频帧后停止交付画面；软件解码避免该固定帧数资源寿命问题；
- 播放期间以成功取得的软件帧作为视频心跳；当 WaterMedia 未报告暂停、加载或缓冲，播放器时钟仍持续推进，但连续 5 秒没有新视频帧时，客户端保留最后一帧、重新解析媒体来源、重建播放器，并按服务端时间恢复播放；
- 自动恢复会在日志中记录断帧时长、播放器进度、服务端目标进度和恢复次数，用于区分固定媒体时间戳、网络中断与解码线程停止；
- Bilibili 软件帧在上传时自动做上下翻转，等价于 Z 轴旋转 180° 后再左右翻转；该修正不作用于直连 MP4、图片或 Camera；
- 画面落后时丢帧，画面领先时等待；
- 暂停、跳转、换源和循环都会清空帧队列及音频队列。

解码线程不能调用 Blaze3D。它只产出带时间戳的 CPU 像素帧；渲染线程负责创建、更新和销毁 GPU 纹理。分辨率变化时在渲染线程重建纹理。

## 图片加载

图片先下载到有大小上限的内存或客户端缓存，再解码一次并上传纹理。首期限制：

- 响应体最大 20 MiB；
- 解码尺寸最大 8192×8192；
- 最多跟随 5 次重定向；
- 连接和读取均有超时；
- 校验实际解码结果，不只相信扩展名或 `Content-Type`。

动图首期只显示第一帧。

## 声音

WaterMedia 的 `ALEngine` 在 Minecraft 已创建的 OpenAL 上下文中输出音频。Differangle 配置该播放器公开的声源句柄，使每块有声屏幕拥有一个空间声源：

- `attenuation=none`：监听者位置变化不改变音量；
- `attenuation=linear`：以屏幕中心为声源，到 `audibleDistance` 线性衰减至静音；
- 最终增益为媒体 `volume` 乘以游戏对应音量分类的增益；
- 屏幕禁用、换维度、区块卸载或会话关闭时立即停止并释放缓冲。

每块屏幕当前拥有独立的解码会话、画面纹理和空间声源。跨屏幕共享解码与纹理属于后续性能优化。

## 多人和安全边界

服务器同步原始 URL、播放状态、基准位置和基准游戏刻，客户端各自解析、下载和解码。服务器不代理媒体字节。加入、换源、跳转和暂停以服务端时间对齐；连续播放期间允许 WaterMedia 时钟产生少量自然漂移，下一次控制操作会重新对齐。服务器离线时世界游戏时间不前进，媒体进度也不会跨停服时间推进。

由于服务器可以向客户端同步 URL，网络加载前必须实施客户端信任策略。当前 URL 校验会拒绝凭据、回环、链路本地和私有入口地址；图片加载还会重新校验每一次重定向。FFmpeg 内部的视频重定向无法由现有校验层逐次检查，因此在服务器信任确认完成前，只应在可信服务器使用媒体 URL。

## 当前实现状态

- **已完成**：媒体配置、NBT 兼容、命令、三页编辑界面和客户端会话生命周期。
- **已完成**：PNG/JPEG 下载、限制检查、解码、GPU 上传和资源释放。
- **已完成**：WaterMedia MP4/Bilibili 播放适配、暂停、跳转基准、循环、画质选择、固定帧缓冲与纹理复用，以及时钟推进但视频断帧时的自动恢复。
- **已完成**：WaterMedia OpenAL 声源、Minecraft 音量分类、不衰减和线性距离衰减。
- **已完成**：以外部依赖方式接入 WaterMedia 的全平台 FFmpeg 原生包和 Bilibili 平台解析。
- **已完成**：基于服务端游戏时间的多人播放进度、加入时定位，以及暂停状态的 WaterMedia 进度校正。
- **已验证**：27 项测试、正式构建、依赖未混入 Differangle JAR，以及真实客户端中的 Binaries 提取、Bilibili 平台注册、FFmpeg 初始化和 Minecraft OpenAL 启动。
- **待回归**：在游戏世界中分别播放真实图片、MP4 和 Bilibili 地址，并验证多屏幕卸载、换维度和长时间播放。
- **待实现**：WebP、临时 URL 无缝恢复、客户端服务器信任确认、跨屏幕资源共享和原生 GPU 纹理零拷贝。

WaterMedia 和 WaterMedia Binaries 使用 Defensive Public Source (Non-Commercial) License v1.0.1，均作为外部依赖安装。
