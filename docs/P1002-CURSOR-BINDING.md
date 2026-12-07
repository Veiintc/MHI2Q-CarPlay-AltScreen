# P1002 小白圆点接线进度

## 2026-12-08 V4.2

采用 LuKa `d2cfa14` 的 `PadGestures`。单指位移唤出圆点，实体旋钮按下和抬起生成点击，按住旋钮滑动可拖动。触摸板轻点只定位。点击反馈从 18 像素放大到 24 像素，旋转旋钮交还原厂焦点。

双指同向平移通过 DSI 发送。捏合使用 LuKa 接收器的 `0x0042` 就绪令牌和 `0x011c` 双触点报告。当前有线接收器提供 DSI 路径，无线接收器包含双触点 HID。P1002 的真实双指距离字段、主屏捏合和汽车 HMI 绘制需实车复测。[LuKa 手势源码](https://github.com/luka-dev/mib2q-carplay-rgi/blob/d2cfa14159789e84bfa57cfc7b50d9c0aa37dd1a/java_patch/com/luka/carplay/input/PadGestures.java) · [LuKa 接收器双触点源码](https://github.com/luka-dev/mib2q-carplay-rgi/blob/d2cfa14159789e84bfa57cfc7b50d9c0aa37dd1a/hook/touch_cursor/pinch.c)

## 2026-12-05 小圆点点击试装版

圆点纹理由 12×12 增到 18×18。CarPlay 的按下和释放调用均成功返回后，圆点以同一中心放大到 24 像素，140 毫秒后恢复。轻点期间以初始落点为基准计算位移，吸收阈值内的抖动。越过阈值后进入移动状态，手指移回原处也不会触发点击。3 秒隐藏和首次接触显示逻辑沿用定时器修复版。

现代触摸板的事件携带手指数，检测到多指会取消单指点击。旧 AB3 面板的显式双击事件可以确认一次待发送的轻点，后续重复确认不会补发。双指滚动和捏合缩放还需要实车确认事件序列、坐标及 CarPlay 端支持，再确定映射。

随包 MU1316 参考源码注明早期双指平移／捏合代码已移除，因为参考车机采样只有一个活动触点。保留的 `onTwoFingers()` 仅重置单指状态。P1002 原厂 `updateGesture2` 提供手指数和一组位置／增量参数，上一轮 P1002 实车日志只记录事件编号，尚未核实双指输入时实际收到哪些字段。[MU1316 参考代码](../Toolbox/carplay_alt_screen/hmi/vendor/src/com/luka/carplay/cursor/CursorController.java#L217) · [P1002 原厂输入](../evidence/de.audi.kbd.dsi.KbdListener.txt#L1222)

原厂输入队列、触摸板两条输入路径、渲染、实体按键、菜单和 SD 安装／回退均已通过主机回放，车机显示和手感待验证。SD 包接受当前实车的定时器修复版，`restore` 可恢复该版本。[SD 更新包](../outputs/p1002-cursor-click-20261205-v2/P1002-Cursor-Click-SD.zip) · [构建与回放日志](../outputs/p1002-cursor-click-20261205-v2/binding/build.log)

## 双指原始事件诊断版

原厂 KeyPanel 定义了双指拖动 `9`、双指快划 `10` 和缩放 `11`。现代 pad-9 路径在原厂监听器里根据手指数发出按下、移动和抬手，原始手势编号没有随这些事件传下去。诊断版在这之前记录编号、手指数、坐标、两个原始参数和面板时间。每次 HMI 启动最多采样 48 条 `PAD_RAW`，包括 12 条普通对照和 36 条多指、抬手过渡及其他特殊输入。已回放确认连续双指移动会限流，抬手会保留，无效回调会被忽略，双指仍会取消单击。[原厂监听器](../evidence/de.audi.kbd.dsi.KbdListener.txt#L1360) · [回放日志](../outputs/p1002-cursor-gesture-trace-20261205/binding/build.log)

解压到 SD 的 `P1002-Cursor-Gesture-Trace`，执行 `UPDATE.sh` 并手动重启 MMI。进入圆点模式，依次轻点、单指滑动、双指并拢同向滑动、捏合和张开，每项之间停一下。执行 `COLLECT.sh` 后带回目录内的 `gesture-trace.txt`。该包可从定时器修复版或点击反馈版更新，两种回退入口均已演练。[诊断 SD 包](../outputs/p1002-cursor-gesture-trace-20261205/P1002-Cursor-Gesture-Trace-SD.zip)

在电脑上运行 `py -3 Tools/read_p1002_gesture_trace.py <gesture-trace.txt>` 可查看带原厂手势名称的 JSON。输出保留手指数、坐标、两个原始参数和面板时间，并标出日志中是否出现双指拖动和缩放事件。已用合成日志核对连续动作、抬手、掌压、负值参数和截断行。[解析工具](../Tools/read_p1002_gesture_trace.py)

2026-12-05 定时器修复版已在 A5 CN P1002 重启后显示圆点。实车异常源于 `P1002WhiteDotSession` 定时器使用 0 ms，原厂 Timer 要求延迟大于 0，控件因此未完成注册。改为 1 ms 后实车日志显示控件注册、渲染节点和触摸入口均正常，用户确认圆点出现。主机回归已补实际控件连接及原厂 Timer 构造。当前版保留每次 HMI 启动最多 96 条的诊断日志。移动、点击与旋钮仍待用户确认。[当前 JAR](../outputs/p1002-cursor-timerfix-20261205/carplay_hook-cursor-timerfix.jar) · [实车回执](../outputs/p1002-cursor-timerfix-20261205/vehicle/validation.json)

2026-12-03 v15 在 v14 的触摸板菜单中加入关闭档。新会话读取关闭、滑动切焦点或小圆点设置，迁移时兼容 v14 的两个选项。关闭档仅在 CarPlay 主画面过滤触摸板输入。P1002 原厂字节码的 6 个补丁类共加入 15 处接线，覆盖 pad-9 和 AB3 的手势来源。主机回放通过，实车 EAL 显示和输入待验证。[MMI 设置](MMI-SETTINGS.md#p1002-v15-触摸板模式)

2026-12-04 实车按键诊断包另行覆盖了 `KbdListener`，启动时 `ATIPKbdServices` 报该类 `NoClassDefFoundError`，原 JAR 已回退并正常启动。v15 审查包也带有外置的 major 49 `KbdListener.class`，因此保留为离线审查产物，待验证车机的类加载兼容性后再安排安装。现有错误栈只能确认加载失败，尚不能确定 class major 是具体原因。[实车记录](../采集记录.md#2026-12-04-原厂-keypanel-跟踪核对)

2026-12-04 审查版在 major 46 的 `DSIKeyPanelReplyService.handleCallMethod` 读取 KeyPanel 的键、编码器和手势来源。来源随队列里的原厂 HMI 事件传递。NAV/MAP 与 TEL 用这条链路识别物理松手触发的快捷键。原厂固件提供 `KbdListener`。合并 JAR 的 159 个类均为 major 46。主机用原厂 reply service、dispatcher、键盘监听器和 HMI 队列回放了 pad-9、AB3、旋钮、来源未知和处理异常。关闭、滑动和圆点模式均通过回归。实车启动、输入和 EAL 显示待验证。[审查 JAR](../outputs/p1002-console-keys-boundary-20261204/carplay_hook-console-keys-v15-keypanel-review.jar) · [绑定构建日志](../outputs/p1002-console-keys-boundary-20261204/binding/build.log)

## 2026-12-03 v13

- 单指滑动采用 0.55–2.4 倍平滑增益。绝对采样按触摸板尺寸归一化速度，保留亚像素移动。低速增益带来的小位移不会把实际拖动误判为轻点。
- 圆点在当前接触前可见时才允许轻点。首触或超时后的第一次接触只显示圆点，pad-9 和 AB3 各自沿用原厂事件序列。
- 空闲 3 秒后隐藏并恢复键盘模式，再触碰时从原坐标继续。旋钮旋转、按下和原厂摇杆路径沿用 v12。审查版通过默认关闭的实验系统属性 `p1002.touchcursor` 启用。
- [v13 合并审查 JAR](../outputs/p1002-cursor-hmi-merged-20261203-v13/carplay_hook-basevideo3-cursor-review.jar)（153 类）和 [构建记录](../outputs/p1002-cursor-binding-20261203-v13/build-report.json)。手势和原厂事件链主机回放通过，实车验证待完成，当前为审查版。

## 2026-11-23 v12

使用用户提供的历史 P1002 `LSD.JXE` 转换 JAR，已把 raw DSI keyboard ID 从真实 OEM
producer 保留到异步 ATIPEvent 队列。pad-9 与旋钮虽然共享 terminal 0，但来源标签
分别来自原厂 `KbdListener.updateKeyInternal/updateEncoderInternal`，并在
`KeyBoardManagerImpl` 入队前标记；标签未知、键盘类型未知、异常或关闭开关时都回到
原厂分发。主机测试还覆盖了屏幕 layer 1 的真实 OEM renderer 选择、私有 parent、圆点
image 生命周期及销毁顺序。

v12 构建审查 JAR SHA-256：
`00b6ce4caf18c72e79d6d97ef5542e2bbc09017a0739b9411ea2b4f96b29e16f`。
合并审查 JAR（153 个类）SHA-256：
`6ebad7fa248e18bf0fb12ca6943c364363e63b485b7de08125be9ab07a920c1d`。
API/描述符比较通过，AltScreen 机制未改；`native_eal_rendering_tested=false`、
`vehicle_tested=false`、`installable=false`。P1002 的 `KbdListener` 原厂类为 major 49，
其余新增运行时类保持 major 46；这是合并报告中明确记录的 OEM 版本差异。

v12 新增 6 个 OEM 补丁类路径、11 个 hook，并把原始来源作用域作为独立测试。历史下方
的 v6 数量、哈希和“边缘来源未绑定”描述均为旧候选记录。

## 当前交付物

历史 P1002 `LSD.JXE` 已转换并核对关键 OEM API。基于这份 API，光标审查版已经从
独立绘图组件推进到可并入现有 HMI JAR 的候选：

- 审查输入：历史 JXE 转换 JAR，SHA-256
  `a89b22aa495b410c46e5c2941c6f18cfa8933c00616ea0135bca047b01f95bd1`。
- 现有 AltScreen HMI：136 个 major 46 类，SHA-256
  `659f62d892f350c26ee6842fab1656655d04a18d1b707ff4849b3325373d6c58`。
- v12 光标合并审查 JAR：153 个类，SHA-256
  `6ebad7fa248e18bf0fb12ca6943c364363e63b485b7de08125be9ab07a920c1d`。
- v12 光标构建审查版 SHA-256：
  `00b6ce4caf18c72e79d6d97ef5542e2bbc09017a0739b9411ea2b4f96b29e16f`。

合并时没有类名冲突。相对原 HMI，增加 17 个类：11 个光标/状态类和 6 个受保护的
P1002 OEM 类。原 HMI 136 个类没有缺失，描述符/API 检查通过，既有 HMI 主机回归
`HMI_SPORT_SAME_VIEW_REAPPLY`、`HMI_STATE_ETA_CONTEXT_UTF8` 通过。

构建源码闭包已核对：本轮构建使用的源码、ASM 工具、主机测试及导入的 Python
辅助模块共 23 个必要文件均进入 Git/source-archive 清单，无遗漏。
记录：`outputs/p1002-cursor-hmi-merged-20261123-v2/source-closure.json`（v12 为 23 个文件）。这不包含
专有 OEM 类路径或 JDK/SDK，它们仍需按构建说明作为外部输入提供。

## 接线边界

`KeyInputListener.processEvent()` 先进入安全拦截器；失败或不匹配时继续原厂分发。
这是 2026-11-23 对旧草稿的修正：原厂事件队列接收者是 KeyInputListener，不能假设
event.getReceiver() 是窗口。监听器构造器提供 terminal ID 和 framework，接入点据此
查询对应的 RootWindow；不再修改全局 ATIPEvent。CarPlay
代理在成功的 `startService` 前后发布一代会话，断开时撤销；按压和释放序列在同一
代理锁内完成。页面工厂把独立的 `ContainerController` 添加到 P1002 的
`3200000` 页面，节点由 OEM `ScreenRendererHigh` 的子控件连接流程创建。圆点只
使用该子控件自己的节点，不修改 AltScreen 的显示上下文、节点或渲染器。

坐标来自 `ServiceConfiguration` 的协商分辨率、offset 和触摸板分辨率。物理显示
毫米字段仅被保留在配置中，不参与像素换算。对 800×480、960×540、1024×480 和
custom 四种 CarPlay 枚举均有边界检查。

P1002 `KbdService` 的模式接口不接受参考实现直接使用的 `setRecognizerMode(6, null)`。
补丁只在显式系统属性 `p1002.touchcursor=true` 时把模式 6 映射到原厂 DSI 模式；
模式失败则清除接线并回退。v12 只在已绑定 pad 来源时拦截触摸板 encoder 64/65
及对应 joystick 事件；来源不明或键盘类型未知时继续原厂分发。

## 已通过的测试

- `P1002_POINTER_GESTURE_PASS`：锚点、精细增量、拖动、多指、掌压、时钟回退、边界和
  绘制失败。
- `P1002_CURSOR_BINDING_HOST_PASS`：OEM dispatch 回退、分辨率枚举和 offset。
- `P1002_CURSOR_SERVICE_GENERATION_PASS`：能力位、失败启动、旧代撤销、释放异常和
  并发 removeDSIService。
- `P1002_DOT_VIEW_LIFECYCLE_HOST_PASS`：EAL 测试替身下的创建、复用、跨线程拒绝、
  隐藏、一次销毁和失败清理。
- `P1002_CURSOR_UNTOUCHED_METHODS_PASS count=178 modified=10`：六个 OEM 类的目标方法
  变化受结构检查保护；重复打补丁和变异键盘模式表均拒绝。
- 圆点像素测试：`WHITE_DOT_GEOMETRY_PASS size=12 rgba=576`。
- `P1002_OEM_KEYBOARD_REPLAY_PASS`：真实 P1002 KbdListener 的现代分支只产生
  `[10904,10911,10905]`，旧 AB3 分支产生 `[10904,10912,10905,10906]`。现代分支没有
  独立点击事件，旧草稿“等待显式 TAPPED”会漏掉点击，已按路径分开处理。
- `P1002_CURSOR_OEM_PIPELINE_PASS`：原厂 producer、队列和输入监听器贯通后，
  新旧触摸板均点击一次；最终位移未合并、拖动、多指、掌压均不点击；旋钮和页面
  切换继续原厂分发，页面切换恢复 mode 25。框架服务、DSI 和 EAL 仍用测试替身。
- `P1002_CURSOR_OEM_MODE_PASS`：原厂 KbdHandler 实际进入 DSI `9:6`，保留电源、
  相同模式、非触摸键盘和缺失 DSI 拒绝条件，恢复 mode 25 通过。
- `P1002_CURSOR_OEM_SOURCE_QUEUE_PASS`、`P1002_INPUT_SOURCE_SCOPE_PASS`：真实 OEM
  producer 到异步队列的来源标记、嵌套/异常/并发作用域和单次消费通过。
- `P1002_CURSOR_OEM_RENDER_PASS`：真实 OEM ScreenRendererHigh 的 layer 1/index 150、
  私有 parent、圆点 image 先于 parent 销毁顺序通过；仍是 EAL 替身。

## 尚未完成

`native_eal_rendering_tested=false`、`vehicle_tested=false` 仍成立。OEM renderer 的
host 回放已确认 layer 1/index 150 与私有 parent 生命周期，但尚未证明圆点在真实
P1002 的 CarPlay 视频上层显示、终端实际安全区域及来电/地图/页面切换时的恢复。历史 JXE 也尚未证明等于当前车机文件。

本地 LuKa 相关集成材料也出现同一屏幕编号表述：
`TERMINALMODEIPODOUT` 的 CarPlay screen ID 是 `3200000`，并在运行时再次检查当前
窗口实例。记录见 `outputs/p1002-screen-id-crosscheck-20261122.json`。材料的上游
修订和独立固件来源尚未验证，不能把这些本地副本当作独立实车证据；报告明确记录
`reference_origin_verified=false`。当前没有改变 `vehicle_tested=false` 的状态。

因此合并 JAR 明确标记 `installable=false`，没有替换当前生产 HMI JAR，没有生成
绿菜单安装入口，也没有复制到 SD。下一步应先用独立诊断方式在 P1002 车上观察
`3200000` 页面、协商窗口和真实触摸事件，再决定是否允许制作安装包。
