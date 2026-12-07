# P1002 与 LuKa CarPlay 设置对照

上游基线为 `luka-dev/mib2q-carplay-rgi` 的 HEAD `20c94f51c0f0ae88b154c12e4f604643ba23022c`，核对了实际定义菜单和保存动作的 `CarPlaySettingsUi.java`。P1002 一侧对照本项目的 `CarPlayMenuConfig.java`、`altscreen_config.sh`、卡片及 RGI 模块，以及车机当前使用的按键和触摸板代码。[LuKa 菜单源码](https://github.com/luka-dev/mib2q-carplay-rgi/blob/20c94f51c0f0ae88b154c12e4f604643ba23022c/java_patch/com/luka/carplay/connectivity/CarPlaySettingsUi.java)

| LuKa 菜单项 | P1002 对应和差异 |
| --- | --- |
| Console Keys Open CarPlay | 已有「实体按键直达 CarPlay」，默认关闭。保存时刷新当前按键处理。 |
| Route Guidance | 已有「RGI 转向箭头」和原车黑框等显示控制。LuKa 将仪表及抬头显示的逐向导航合为一个选项，P1002 的开关对应本项目现有箭头链路。 |
| Maneuver Cards Position | 已有手机卡片位置。本项目为左、右、上，上游为左、中、右。中间档未接入。 |
| Maps on Cluster | 已接入「仪表地图总开关」。关闭后仪表使用原车地图层，同时保留独立的 RGI 转向层。重启 MMI 生效。 |
| Map Cards during Guidance | 「导航时自动隐藏地图卡片」暂不可用。LuKa 使用 `CMD_ALT_RGI` 让原生接收器随 RGI 状态切换地图显示请求。P1002 实车备份的 `libcarplay_altscreen.so` 尚未找到等效接口。 |
| Guidance Maneuver Preview | 已接入「始终显示下一转向／距离远时显示沿道路方向」。RGI 的 BAP 和 GPU 箭头共用该设置，下一次导航更新时生效。 |
| Spatial Audio | 现有 P1002 菜单缺少该项。LuKa 的多声道音频控件仅在外置功放及相应音频处理链启用时可用。 |
| UpMix | 现有 P1002 菜单缺少关闭、普通、强三档。与空间音频共用上游的功放和音频处理可用性判断。 |

P1002 已有触摸板三档、短按 Siri、RGI 黑底透明度、原车转向黑框、第二屏帧率／分辨率／物理尺寸和恢复 SD 配置。本版新增的仪表地图和转向预览已做主机回放，待实车核对仪表画面。音频选项和卡片联动仍待接入。
