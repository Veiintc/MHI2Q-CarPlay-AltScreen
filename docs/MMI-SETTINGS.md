# MMI 中的 CarPlay 设置

2026-12-06 的试装版将原车 CarPlay 设置分为按键与触摸板、导航与转向提示、第二屏显示。每项提示以实际配置读取时机为准。[安装和当前菜单](P1002-CARPLAY-SD.md) · [LuKa 上游菜单对照](P1002-LUKA-SETTINGS-AUDIT.md)

## P1002 实体按键直达 CarPlay

在原车 **设置 → CarPlay 设置 → 实体按键直达 CarPlay** 选择开启。默认关闭，保存后立即生效。CarPlay 连接时短按 NAV/MAP 打开导航，MEDIA 打开正在播放，TEL 打开电话，RADIO 打开媒体。配置由同版本的 `altscreen_config.sh` 保存到 `menu.ini` 的 `console_keys.enable`。恢复 SD 配置时读取 `config.ini` 的 `[console_keys]` 和 `enable`。

NAV/MAP、TEL 沿用原车组合键的判定。物理松手触发原厂按下事件时走快捷键，原厂定时器触发的按下事件交回原车。MEDIA、RADIO 使用 500 ms 的松手窗口。CarPlay 有活动通话或来电时，TEL 交回原车。实车还需验证按键边界、电话场景及车机是否应用目标页请求。

当前审查版在原厂 KeyPanel DSI reply service 读取键盘来源，让车机继续从原厂固件加载 `KbdListener`。合并 JAR 的 159 个类均为 Java 1.2（major 46）。四键实车样本回放、菜单保存、触摸板三档和旋钮回归通过。实车启动和 CarPlay 落页待验证。[实体按键与触摸板审查 JAR](../outputs/p1002-console-keys-boundary-20261204/carplay_hook-console-keys-v15-keypanel-review.jar)

## P1002 v15 触摸板模式

在原车 **设置 → CarPlay 设置 → 触摸板模式** 选择 **关闭**、**滑动切焦点** 或 **小圆点**。默认是滑动切焦点。选择保存到车内 `menu.ini`，重连 CarPlay 时生效。

- **关闭**在 CarPlay 主画面屏蔽触摸板手势及已识别的触摸板导航事件。旋钮转动、按下和原车页面仍按原方式操作。
- **滑动切焦点**使用原厂触摸板焦点控制。
- **小圆点**请求触屏能力，沿用 v13 的滑动加速、3 秒隐藏和首触只亮点。会话尺寸不符合要求时回到滑动切焦点。

车内设置使用 `touchpad.mode`，值为 `off`、`swipe` 或 `dot`。恢复 SD 配置后读取 `config.ini` 中 `[touchpad]` 的 `mode`。同一文件中优先读取 `mode`，旧版 `touchpoint=false` 对应滑动切焦点，`touchpoint=true` 对应小圆点。触摸板模式菜单随合并版 HMI 提供。

主机检查覆盖三档菜单、配置保存和恢复、旧设置兼容、重连切换和原厂键盘事件回放。实车验证待完成。[v15 菜单与白点审查包](../outputs/p1002-cursor-menu-20261203-v15-verified/P1002-WhiteDot-Settings-Review-v15.zip)

## 现有 Settings 功能

本版本把 `CarPlay 设置` 注册到原车 `Settings` 模块的主设置列表，位置与
`Connection manager` 同级。它使用 CN P1002 的已检查 Settings 状态图：进入事件
打开新增页面，原车返回事件返回到原设置页；如果状态表数量或关键根状态不匹配，
扩展会拒绝挂载并保留原车 Settings。

页面提供以下项目：手机转向卡片开关和位置、内置 RGI 开关、原版 RGI 黑底透明度、
原车转向黑框、短按语音键唤醒 Siri、第二屏帧率、分辨率、物理尺寸，以及恢复 SD
配置。配置值通过运行时的 `menu.ini` 逐项覆盖 `config.ini`；没有覆盖的项目继续
使用 SD 配置，恢复 SD 配置会删除覆盖文件。显示类设置在完整 MMI 重启时重新
初始化显示链路，避免在导航会话中热改尺寸。

当检测到 `RGI/` 自定义卡包时，内置 RGI 的三个相关项目会显示为不可用；这是
现有卡包优先级规则，避免菜单显示的设置与实际渲染来源不一致。

安装包仍通过绿菜单 `INSTALL` 安装，`RESTORE ORIGINAL` 可回滚。主机测试覆盖了
真实 P1002 OEM 状态表、菜单 widget 构造、模型/文本绑定、逐项持久化和安装升级时
`menu.ini` 保留；P1002 实车上的布局、字体、旋钮/触控和双视图行为仍需现场验证。

2026-11-23 已使用历史 P1002 `LSD.JXE` 重新编译并核对 HMI：136 个 major 46 类，
API/描述符比较无差异，Settings 类已进入候选 JAR。主机输出：
`MENU_NAVIGATION=PASS`、`MENU_WIDGETS=PASS`、`MENU_CONFIG=PASS`。

当前 Settings v4 恢复保护包：[V4.1-Fix2-Source-Port-SportFix1-CarPlay-Settings-SD.zip](../outputs/menu-settings-v4-recoveryfix/package/V4.1-Fix2-Source-Port-SportFix1-CarPlay-Settings-SD.zip)

整包 SHA-256 见同目录 `package-sha256.txt`；SD 的实际合并文件以根目录校验清单为准。
包内 HMI JAR SHA-256：`659f62d892f350c26ee6842fab1656655d04a18d1b707ff4849b3325373d6c58`。
该包仍标记 `VEHICLE_VALIDATION=PENDING`，未声明实车安装成功。

2026-11-23 SD 准备时发现旧 v2 漏写安装器必需的 BUILD_INFO 字段，真实预检查会
拒绝安装。v3 补齐与已有二进制一致的 JAR 大小/cksum、旧显示 ABI 标记和镜像状态，
同步更新校验与来源清单，未重编或替换五个核心程序。构建/打包现在都运行真实只读
安装预检查，正常包通过，损坏 JAR 与缺少镜像标记的反例均拒绝。卡上的具体步骤见
`本次安装说明-A5-P1002.md`；不要按旧 README 的多个安装模式操作。

v4 进一步修复 INSTALL/RESTORE 目录回滚、备份校验及升级时车内备份保留。
28 项主机故障测试通过，打包要求测试回执中的脚本哈希与成品一致。
卸载旧版前必须完成车内原车备份复制及校验，失败则拒绝移除旧版。
恢复目标是原车状态；测试不等于 QNX 实车断电验证。细节见 [恢复保护](INSTALL-RECOVERY.md)。
