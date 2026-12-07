# P1002 CarPlay 设置与 SD 诊断入口

`Tools/build_p1002_carplay_sd.py` 生成的 SD 试装包 适用于 `MHI2Q_CN_AUG22_P1002 / MU1002` 和现有 ATScreen Toolbox。支持从本车已验证的定时器修复版、平铺设置版和上一版分组设置 HMI 更新。菜单、安装回退和日志流程已在电脑上回放，MMI 上的排版、实际重启与实车数据待确认。

## 车机「设置 → CarPlay 设置」

| 二级菜单或入口 | 项目 | 生效时机 |
| --- | --- | --- |
| 按键与触摸板 | 实体按键直达 CarPlay | 保存时刷新按键处理。CarPlay 连接时可用。 |
| 按键与触摸板 | 触摸板模式 | 保存后断开并重连 CarPlay，重新协商触屏能力。 |
| 按键与触摸板 | 短按语音键唤醒 Siri | 重启 MMI 时重新解析语音键配置。 |
| 导航与转向提示 | 手机转向卡片、卡片位置、RGI 转向箭头、原版 RGI 黑底不透明度、原车转向黑框 | 当前安装链在 MMI 启动时重新解析这些配置。识别到自定义 RGI 卡包时，内置 RGI 的三个选项显示为不可用。 |
| 导航与转向提示 | 仪表地图总开关 | 默认开启。重启 MMI 后应用到仪表显示层。关闭 CarPlay 地图时保留原车地图和独立的 RGI 转向层。 |
| 导航与转向提示 | 远距离转向预览 | 保存后随下一次导航数据更新应用。默认「距离远时显示沿道路方向」。RGI 开启时也可选「始终显示下一转向」。 |
| 导航与转向提示 | 导航时自动隐藏地图卡片 | 暂不可用。实车备份的接收器中尚未找到可用的运行中切换接口。 |
| 第二屏显示 | 帧率、分辨率、物理尺寸 | 重启 MMI 后重新初始化第二屏。 |
| CarPlay 设置首页 | 恢复 SD 配置 | 清除车内覆盖项。实体键即时刷新，触摸板在重连时刷新，转向预览随导航更新，其余配置在重启后重读。 |

每一行的原厂提示区显示对应说明。仪表地图总开关控制仪表显示层，原生第二屏视频流仍可能协商。用 SD 配置预设时，可以在 `[screen]` 使用 `cluster_maps=false`，在 `[rgi]` 使用 `maneuver_preview=next` 或 `maneuver_preview=follow_road`。仪表启动时读取车机内已同步的配置。与 LuKa 上游功能的对应和缺项见 [菜单对照](P1002-LUKA-SETTINGS-AUDIT.md)。

## 安装、还原和诊断

1. 将 ZIP 中的 `P1002-CarPlay` 解压到 SD 根目录。`Custom/GreenMenu` 仅用于仍支持自定义 Toolbox 页面 的车辆。车机有多个 SD 插槽时，只插一张包含本包的卡。
2. 这个车机没有 `P1002 CarPlay` 或 `Update Toolbox` 入口。直接在 QNX SSH shell 中执行实际 SD 挂载路径下的脚本。常用的第一槽位示例为 `/bin/sh /net/mmx/fs/sda0/P1002-CarPlay/INSTALL.sh`。看到 `P1002_CURSOR_FILES_VERIFIED` 后手动重启 MMI。回退使用 `/bin/sh /net/mmx/fs/sda0/P1002-CarPlay/RESTORE.sh`，完成后同样重启。
3. 诊断采集直接运行 `COLLECT.sh`。例如 `/bin/sh /net/mmx/fs/sda0/P1002-CarPlay/COLLECT.sh wired 60 2`。它会把 CPU、进程内存估算和 `uap0`、`carplay0` 计数写入固定滚动槽位。`RESTORE-GREEN-MENU.sh` 只在曾经导入过旧实验页的车辆上使用。

```sh
/bin/sh /net/mmx/fs/sda0/P1002-CarPlay/RESTORE-GREEN-MENU.sh
```

`COLLECT INCIDENT` 在复现且尚未重启 MMI 时执行。输出 `P1002-CarPlay/records/incident.0.txt`。空闲、有线、无线配对和无线使用记录在后台各采 60 秒，每 2 秒取样。`CAPTURE STATUS` 查看当前或最近一次结果。

- 记录整机和关键进程的 CPU、内存，以及 `uap0`、`carplay0` 的收发速率、链路状态、包数、错误和接收队列丢包。私有 RAM 是估算值。接口计数覆盖整个接口，Wi-Fi 重传与媒体时延需另测。
- SD 按五个类型分别保留 3 份，`.0` 最新。单份最多 256 KiB，含所有暂存时最多 5 MiB。HMI 的内存日志保留当前和上一段，各最多 512 KiB。需要把重启前的异常留在 SD 时，先运行异常采集。异常记录包含最近的仪表地图配置结果，打开详细 HMI 日志时也包含转向预览模式。

```powershell
py -3 Tools/read_p1002_usage.py 'F:/P1002-CarPlay/records/incident.0.txt' --output usage-summary.json
py -3 Tools/read_p1002_gesture_trace.py 'F:/P1002-CarPlay/records/incident.0.txt' --output gesture-summary.json
```

HMI 使用 ECJ 3.33.0 编译为 Java 1.2。诊断采样器使用 Zig 0.14.1 与 QNX 6.5 SDK 构建为 ARMv7。SD 内 `P1002-CarPlay/SHA256SUMS.txt` 的路径相对于卡根目录。
