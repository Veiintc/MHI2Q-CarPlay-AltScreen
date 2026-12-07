# CN P1002 小白圆点移植

2026-12-03 v13 的滑动加速、轻点条件、3 秒隐藏和审查包见 [v13 记录](../docs/P1002-CURSOR-BINDING.md#2026-12-03-v13)。以下保留 v12 构建记录。

## 2026-11-23 v12 状态

在用户提供的历史 `LSD.JXE` 上新增了原始 DSI 输入来源的队列绑定，并通过原厂
`KbdListener → KeyBoardManagerImpl → ATIPEvent → KeyInputListener` 回放验证。触摸板
pad-9 的边缘方向事件可被圆点接线消费，旋钮、未标记来源和未知键盘类型继续原厂
分发；producer 异常会恢复来源作用域，不会污染下一事件。实际 OEM renderer 回放还
验证了 screen layer 1 的 `secondaryScreenAbove`、index 150、私有 parent 创建和
image 先于 parent 的销毁顺序。这个测试仍使用 EAL 替身，不能证明 QNX 原生绘制或
视频遮挡关系。

v12 审查输出：

- 光标审查 JAR：`outputs/p1002-cursor-binding-20261123-v12/P1002-WhiteDot-Binding-Review.jar`
- SHA-256：`00b6ce4caf18c72e79d6d97ef5542e2bbc09017a0739b9411ea2b4f96b29e16f`
- 合并审查 JAR：`outputs/p1002-cursor-hmi-merged-20261123-v2/carplay_hook-basevideo3-cursor-review.jar`
- 合并 SHA-256：`6ebad7fa248e18bf0fb12ca6943c364363e63b485b7de08125be9ab07a920c1d`
- 153 个类、无原 HMI 类缺失、描述符/API 比较通过；`installable=false`、`vehicle_tested=false`

v12 仍是 review-only，不能直接放入绿菜单 INSTALL。下面较早的 v6 记录中的“四个类、
六个方法、七处 hook、76 个未触及方法”只描述旧候选，不能作为当前版本的数量或输入
来源结论。

## 实车验证入口

实车验证前先使用
`outputs/P1002-Wireless-Collect-GreenMenu-v3.zip` 的 `COLLECT WIRELESS RUNTIME`。
这个入口只采集证据，不安装审查 JAR；导出目录中的 `diagnostics/text/` 会带回
`/tmp/carplay_hook.log`、圆点相关 trace、AltScreen hook/boot 日志和已有 HMI 控制器日志。
完成一次 CarPlay 页面进入、短按、拖动、旋钮操作、页面离开后，把整个
`runtime_*` 目录带回电脑，再决定是否制作带回退的绿菜单测试包。

当前已完成 **可编译的主屏接线审查版**，没有安装到车辆，也没有修改生产 HMI JAR、
SD 安装器或 AltScreen 机制。审查版仍标记 `installable=false`。

## 本轮实现

- 根据用户提供的 P1002 历史 JXE，锁定终端投屏页面 `3200000`。这个页面也供其他
  投屏模式使用，因此必须同时有已成功返回的 CarPlay startService 会话。
- 使用独立 ContainerController 子控件和 ContainerRendererHigh 扩展，由原厂
  ScreenRendererHigh 为该子控件准备有效 parentNode。没有读取空 redraw root，
  没有使用全局 combi screen，也没有建立第二套显示上下文。
- 12×12 RGBA 白色抗锯齿圆点；按协商视频像素和 x/y offset 绘制。物理毫米尺寸
  不参与坐标计算；视频矩形超出实际终端时拒绝输入接管。
- 首次接触只建立锚点，不把光标瞬移到触摸板位置。支持绝对采样的相对移动和
  有符号 8-bit 相对采样；高分辨率触摸板的细小移动保留小数余量。
- AB3 旧触摸板等待显式 TAPPED；现代 pad-9 分支在零手指的释放事件上判定短单指点击。
  两条路径已用原厂 KbdListener 字节码回放。释放的最终坐标也计入路径，路径移动、
  越界拖动、多指、掌压、滚动、重叠接触、过期事件和时钟回退取消点击。
- DSI 回调只发布不可变会话身份，经 TimerSyncer 通知 HMI 线程清理；EAL 操作限定
  于页面所有者线程。服务更换后旧会话不能再发送触摸。
- 按下/释放通过同一代理监视器序列化，阻止 synchronized removeDSIService 在配对
  中途换掉服务；按下异常后仍尝试释放。五秒空闲、页面离开、断开和销毁清理光标，
  仅当键盘仍是本组件模式时恢复之前的 recognizer mode。
- 绘制/模式切换失败返回原厂输入路径。保留旋钮和 joystick。当前只在已绑定 pad 来源时拦截专用
  触摸板 encoder 64/65 和对应 joystick 事件；来源不明或键盘类型未知时继续原厂分发。

## 与 K3663 参考的区别

P1002 使用 `de.audi.atip.hmi.AbstractWindow` 和 EAL，而参考固件采用另一个窗口包名
及 HWG。参考页面 `240000` 不适用于本固件。

P1002 `KbdService.setRecognizerMode(int)` 原本不接受直接模式 6；其
`KbdHandler.setRecognizerMode(int,boolean)` 在 `0..26` switch 中只映射规定模式，
未映射时 dsiMode 保持 -1 并返回 false。审查补丁为模式 6 增加受开关保护的映射，
仍执行原厂电源检查、触摸键盘检查、DSI 调用和状态写入。

P1002 KeyEvent 没有参考实现依赖的 `getKeySource()`。不能简单复制“按下后 300ms
吞掉 joystick”的推测规则，否则会影响用户的实际摇杆输入。这是当前尚未解决的
输入来源变量，审查版明确保留相关事件，不据此宣称完全消除双重焦点动作。

## 构建与边界

2026-11-23 修正：原草稿假设 ATIPEvent 接收者是 RootWindow，实际键盘事件的接收者是
KeyInputListener。旧的全局 dispatch 拦截已移除，改为监听器构造时记录 OEM 终端和
framework，processEvent 时由该终端解析实际窗口。详见原厂队列回放测试。

`Tools/build_p1002_cursor_binding.py` 固定审查过的历史转换 JAR 哈希，使用本机 ECJ
和 JDK 8 生成 Java 1.2 类。`Tools/P1002TouchCursorPatch.java` 使用 ASM 注入：

| 原厂类 | 变更 |
|---|---|
| KeyInputListener | 构造完成后绑定终端，processEvent 前增加可回退拦截 |
| DSICarplaySafeProxy | startService 前/成功后和 removeDSIService 前发布会话 |
| TerminalModeScreenBag1 | 原有 IPODOUT 页面创建完后附加独立子控件 |
| KbdHandler | 为模式 6 增加受显式实验开关控制的映射 |

当前六个 OEM 类共十个目标方法、十一处 hook。178 个未触及方法的 ASM 文本逐项
相同；重复打补丁和变异模式表均被拒绝。新增 runtime 类 major 46，原厂
KbdListener 保留 major 49。
实验开关 `p1002.touchcursor=true` 默认未开启，未添加到车机启动脚本。

v12 成功输出见上方。

通过的主机检查：

- 原厂单接收者、接收者数组和 null dispatch 回退；协商分辨率枚举及偏移溢出检查。
- 手势锚点、签名增量、累计细小移动、拖动/多指/时钟回退/显示失败反例。
- 实际补丁代理的能力位、成功/失败启动、旧会话撤销、释放异常路径和并发移除。
- 实际 DotView 配合 EAL 测试替身的创建复用、中心偏移、跨线程拒绝、隐藏、一次销毁
  和部分创建失败后的回收。测试替身不证明 QNX 原生绘图成功。
- 圆形像素、透明角、白色中心、对称性与抗锯齿检查。
- 原厂 KbdListener → KeyBoardManagerImpl → ATIPEvent 队列 → KeyInputListener →
  当前窗口的完整主机回放，覆盖新旧触摸板点击、拖动、多指、掌压、旋钮和页面回退。
- 原厂 KbdHandler 的注入模式路径：关闭开关拒绝 6；开启后向 DSI keyboard 9 发送 6；
  相同模式、待机、非触摸键盘、缺失 DSI 仍按 OEM 条件拒绝；恢复 25 通过。

原生 EAL 图层是否显示在视频之上、视频显示区域的实车坐标、触摸板模式 6 的实机
事件序列，以及菜单/来电打断后的恢复仍待验证。边缘来源已经通过 host OEM producer/queue
回放绑定，但仍需 P1002 实车确认。还需要核对独立诊断的
启动回退与日志，才能生成绿菜单实车测试包。不得直接安装这个审查 JAR。

既有 277 个 AltScreen 文件本轮 SHA-256 未变：
`outputs/p1002-altscreen-preservation-20261123-cursor-pipeline.json`。
先前被拒绝的实验桥继续隔离在 `experimental/`，未重新采用。

审查版已与当前 136 类 AltScreen HMI 合并为 150 类候选：
`outputs/p1002-cursor-hmi-merged-20261123-v1/carplay_hook-basevideo3-cursor-review.jar`。
合并没有类名冲突，原 HMI 类的 API/描述符比较通过，现有 HMI 主机回归也通过；
这个 JAR 仍是 review-only，不能放入绿菜单 INSTALL。

2026-11-22 的审查 JAR 已被本轮纠正后的版本取代：它未覆盖实际 KeyInputListener
接收链，也未处理现代触摸板缺少 TAPPED 的情况。不要使用旧候选做实车安装。
