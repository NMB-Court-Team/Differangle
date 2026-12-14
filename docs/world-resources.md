# 持久化摄像机与显示屏

屏幕基座也可切换为 [镜子](mirrors.md)：无需绑定摄像机，设置随屏幕 NBT 保存和同步，仅支持 Texture 渲染。

Camera 和 Screen 由服务端保存并同步，单人与多人采用同一路径。所有人共享屏幕绑定；创建、配置和拆除需要命令权限等级 2。

## 快速使用

1. `/give @s differangle:screen_base`，将基座放在墙面、地板或天花板上。
2. 站到拍摄位置，执行 `/differangle camera create lobby`。初始位置为眼睛位置，朝向沿玩家视线。
3. 执行 `/differangle camera list` 查看 UUID，右键基座，在界面中填写 UUID 并应用。
4. 在“尺寸与画面”页调整尺寸、摄像机分辨率、FPS 和边框厚度。摄像机分辨率单边最多 8192 像素，合计最多 33554432 像素。留空 UUID 可解绑摄像机。“位置与旋转”页分两行填写局部 X/Y/Z 偏移和 X/Y/Z 旋转。

执行 `/give @s differangle:screen_remote` 获取屏幕遥控器。主手持遥控器，对准 64 格内已加载且无遮挡的屏幕正面或基座，右键打开设置。关闭的屏幕也可选中。应用修改需要命令权限等级 2。

主手持遥控器瞄准视频屏幕，按鼠标第一个侧键暂停，再按一次从暂停位置继续。键位可在“选项 → 控制 → 键位设置 → Differangle”中修改。播放控制需要命令权限等级 2。

默认画面为 2 × 1.125 格、256 × 144、15 FPS、FOV 70°。局部 +Z 是画面正面；屏幕与杆没有碰撞或选择框，仅基座可选取。偏移在安装面的局部坐标中计算，旋转按 Y、X、Z 顺序组合成规范化四元数。世界画面使用现有合成渲染事件；基座使用普通方块模型，外壳和杆由同一客户端几何模块绘制，不产生额外 Camera 渲染。

## 服务端指令

```text
/differangle camera create <name> [invisible]
/differangle camera list
/differangle camera status|remove <uuid或名称>
/differangle camera enabled|invisible <uuid或名称> <true|false>
/differangle camera fov|fps <uuid或名称> <value>
/differangle camera pose <id> <x> <y> <z> <yaw> <pitch> <roll> [ticks] [easing]
/differangle camera move <id> <x> <y> <z> [ticks] [easing]
/differangle camera look <id> <yaw> <pitch> <roll> [ticks] [easing]
/differangle camera lock <id> <单个实体> [pos|eyePos]
/differangle camera unlock <id>
/differangle screen bind <x> <y> <z> <camera-uuid|none>
/differangle screen configure <x> <y> <z> <width> <height> <resX> <resY> <fps>
/differangle screen transform <x> <y> <z> <offsetX> <offsetY> <offsetZ> <yaw> <pitch> <roll>
/differangle screen enabled <x> <y> <z> <true|false>
/differangle screen status <x> <y> <z>
```

指令坐标为绝对坐标，名称不含空格；重名时必须使用 UUID。`ticks` 默认 0，即立即设置。`easing` 支持 `step`、`linear`、`smoothstep`；旋转采用 shortest-path quaternion slerp。两点运动与播放进度写入实体存档。

玩家执行 `/differangle camera lock lobby @s eyePos` 后，摄像机保持原位，始终对准该玩家的眼睛。省略 `eyePos` 或指定 `pos` 时对准实体坐标。目标可用玩家名、UUID 或只选中一个实体的选择器指定，须与摄像机同维度，且不能是摄像机自身。`camera status` 和 `camera list` 显示锁定状态。

锁定只控制画面朝向，`move` 仍可移动机位。客户端每次刷新画面时按实体渲染进度插值，刷新频率仍受摄像机和屏幕设置限制。目标未加载或与镜头重合时使用手动朝向，目标恢复后继续锁定。目标 UUID 和瞄准点随摄像机存档。`/differangle camera unlock lobby` 恢复 `look` 或 `pose` 设置的朝向。

`/differangle camera invisible <id> false` 显示轴线、视锥及 UUID，摄像机仍然无碰撞、无选取、无重力和阴影。

隐形使用原版实体的 `setInvisible` / `isInvisible` 和同步标志，NBT 字段为大小写敏感的 `Invisible`，不另存小写 `invisible`。例如 `/data merge entity <UUID> {Invisible:1b}` 隐藏，`{Invisible:0b}` 显示；移除或缺省该标签时按原版约定为 false。模组 `camera create` 指令默认显式设为 true；原版 `/summon differangle:camera` 未指定标签时可见。隐形仅控制实体调试外观，不关闭摄像机画面。

客户端调试入口 `/differangle mode`、`layer`、`status`、`list` 保留。原有临时创建/编辑指令移至 `/differangle preview demo|camera|screen|clear`；这些预览不保存到世界。持久化命令使用 `/differangle camera` 与 `/differangle screen`。

## 生命周期

- 带 NBT 的物品、Ctrl+选取、`/clone` 和结构复制保留 Camera 绑定及配置，但放置目标生成自己的 Screen UUID。复制屏幕不会复制 Camera 实体。
- 普通世界读档保留 Screen UUID；拆除后掉落带配置和绑定的物品，再次放置生成新 Screen UUID。活塞不能推动基座。
- 删除/卸载 Camera 保留 Screen 的绑定，画面黑屏。Camera 再次同步时自动恢复；`bind ... none` 才会清空绑定。
- Screen 关闭保留外壳和连接杆；Camera 关闭立即释放其帧缓存；同一 Camera 的其他有效 Screen 可以继续共享画面。
- 背面不显示画面、不提出 Camera 更新需求。首次画面完成前为黑屏，黑屏不分配 RenderTarget。
- 不加载额外区块，不支持跨维度画面；Camera 和拍摄内容须已同步到当前客户端。

同一 Camera 多屏共享一份 Target：采用启用屏幕中像素面积最大的分辨率，刷新率取屏幕请求最大值与 Camera 上限的较小值。不同宽高比的屏幕会拉伸同一画面。Embedded 模式没有共享 Target，每块屏幕按自己的分辨率宽高比投影，因此同一 Camera 的多块屏幕可以各自设置内部拉伸。

## 录像回放与验证

服务端主线程可用 `ReplayScreens.apply` 恢复已加载屏幕的媒体来源和播放状态。录像包含布局时，也会恢复宽高、分辨率、帧率和镜子开关。传入的 `durationMillis` 为正数时用它覆盖屏幕记录的时长；来源类型或播放地址变化时直接按传入值重置，传 0 就是清零。来源不变且传 0 时保留屏幕当前记录的时长。

`build` 执行核心单元测试。`-PcameraGameTest runCameraTest` 使用 `build/camera-gametest` 中的独立测试世界，覆盖原有内容渲染以及本次资源同步、NBT 复制/恢复、界面、黑屏、恢复、移动和背面过滤；不访问 `run/saves`。
