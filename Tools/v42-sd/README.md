# CarPlay AltScreen V4.2

安装器按车机组件指纹选择包内的兼容清单。此包覆盖已识别的原厂状态、已经匹配的 V4.1 Fix2 Source Port 有线和无线安装状态，以及已有 V4.2 安装状态。首次适配其他固件需要为该固件准备并核对组件清单。

本包包含 Private111 仪表第二屏、方向盘滚轮缩放和 LuKa 无线接收器。圆点模式用滑动唤出圆点，按下中控旋钮点击，按住旋钮滑动可拖动。点击时圆点短暂放大，旋转旋钮可回到原厂焦点操作。双指同向滑动走 DSI，捏合需接收器宣布双触点 HID 就绪。本包的无线接收器包含 HID 支持，有线版可用双指平移路径。手势和双屏需在该版本上实车复测。

车机原生「设置 → CarPlay 设置」提供「系统操作」和「无线设置」。绿菜单、红菜单和重启均需选择确认。无线与 USB 开关分别用在下一次接入。「连接后关闭蓝牙」默认关闭，启用后下次无线连接读取。手机仍通过蓝牙配对和重连，只有该会话的 Wi-Fi iAPChannel 双向收发确认后，接收器才会放行手机的断蓝牙请求。尚未确认 Wi-Fi 双向通信时，接收器会保留蓝牙。持续出图和自动重连待实车验证。

## 微调自定义 RGI 卡片位置

启用自定义 RGI 卡包后，在「设置 → CarPlay 设置 → 导航与转向提示 → 自定义 RGI 卡片位置」可分别调整经典大地图、经典小地图、运动大地图和运动小地图。X 正值向右，Y 正值向下，每档 5 像素，范围为 ±100 像素，0 使用默认位置。格式 1 以原车 KDK 槽为基准，格式 2 以卡包布局为基准。保存后当前仪表卡片立即移动，其他布局切换时使用各自的设置。卡包中设为隐藏的布局仍隐藏。

## 从绿菜单安装

本包使用车机已有的 MIB2 Toolbox `Update Toolbox` 功能。

如果车机已安装上一份 V4.2 整合包，先用原安装卡在绿菜单执行 `RESTORE ORIGINAL` 并重启，再安装本包。解压时保留 `RGI/` 中的自定义卡包。

1. 将 ZIP 解压到 FAT32 SD 卡根目录。重复使用旧卡时，先把旧的 `Toolbox/` 移到电脑备份，保留卡上的 `MMI-Cockpit-Carplay/` 原车备份和日志。根目录与原 V4.2 测试包一致，包含 `Toolbox/`、`Custom/`、`RGI/`、`config.ini` 和 `metainfo2.txt` 等原有路径。所有 AltScreen 安装文件位于 `Toolbox/carplay_alt_screen/`。
2. 停车后插卡，进入绿菜单 `MQBCoding → Update Toolbox`。等屏幕显示 `Done.`，退出再打开绿菜单。此步骤把 SD 卡上的 AltScreen 菜单和启动脚本同步到车机。
3. 进入绿菜单 `MQBCoding → Customization → MMI-Cockpit-Carplay`，确认顶部显示 `V4.2 Integrated`，选择 `INSTALL`。车机会先把本次要替换的文件备份到车机和 SD 卡，再从 SD 一次安装完整套件。原厂状态先运行原版 AltScreen 的备份及安装，再接上本包的无线配置。SD 快照在 `MMI-Cockpit-Carplay/backup/v42-before-install-*`，原版 AltScreen 的原车备份仍保留。`CHECK SD AND VEHICLE` 可查看识别到的起点。
4. 等到 `ALTSCREEN_V42_INSTALLED_REBOOT_REQUIRED`，再重启 MMI。依次测试有线、无线、主屏、仪表和方向盘滚轮缩放。小圆点模式保存后重连 CarPlay 生效。

执行 `Update Toolbox` 时只插这张 SD 卡。如果车机上没有该项，首次同步需要先确认车上 Toolbox 的安装状态。

## 从绿菜单还原

1. 保持此版 SD 卡插入，进入 `MQBCoding → Customization → MMI-Cockpit-Carplay`，选择 `RESTORE ORIGINAL`。
2. 等到 `ALTSCREEN_V42_RESTORED_REBOOT_REQUIRED`，再重启 MMI。

`RESTORE ORIGINAL` 使用 V4.2 快照恢复本次安装前的状态。从原厂状态安装的车机会先撤销无线和运行组件，再通过原版 AltScreen 的还原脚本恢复原厂备份。安装前已有无线 r3 或另一版 V4.2 的车机会回到对应的版本。通过 `Update Toolbox` 部署的 `MMI-Cockpit-Carplay` 菜单可继续使用。

## 从绿菜单采集诊断

在 `MMI-Cockpit-Carplay` 选择 `COLLECT INCIDENT` 采集异常，或选 `COLLECT WIRELESS USAGE` 在后台记录 60 秒性能数据。无线采集结束后再取出 SD。

性能记录含 CPU、进程内存估算、无线接口状态和收发流量计数，写入 `MMI-Cockpit-Carplay/logs/usage/`。每种记录保留三个槽位，`.0` 是最新。原 AltScreen 启动和运行日志继续写到 `MMI-Cockpit-Carplay/logs/` 并按原规则轮换。
