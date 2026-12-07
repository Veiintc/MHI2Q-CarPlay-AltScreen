# V4.1 Fix2 Source Port 源码移植说明

本工作树以 V3.8 Fix1（基线提交 `652448d`）为基础，依据本地 V4.1 Fix2 成品、REA/Ghidra 导出、Java 反编译和成品中的 RGI 规范重建新增行为。**这是可重新编译的源码移植候选版，尚未证明与成品行为完全等价，也未实车验证。**

## SportFix1：运动布局与安全区刷新

本次修订交付到 `outputs/v41-source-port-sportfix1/`，SD 包名为
`V4.1-Fix2-Source-Port-SportFix1-SD.zip`；原 `outputs/v41-source-port/` 包保留。

对照用户提供的 `V3.8Fix2（测试）.zip`（SHA-256
`0e8ecdd9a5919ca11c293466de36978121a7921ce8f29a2ed00d10c4d1cb3141`），
Vineflower 对比确认其 `ClusterStateController.pollHmiState()` 在 Sport 状态变化时
重应用 RGI 图层；V4.1 Fix2 原成品缺少该触发。本次保留 V4.1 的自定义卡包能力，
补上布局类名或 Sport 状态变化时的重应用，而非覆盖整个旧版控制器。
内置 Sport 底板与自定义包隐藏底板的分支原本已在 V4.1 中，继续保留。

针对“运动导航首次不居中，切换后恢复”的反馈，另修复两条可静态确认的刷新遗漏：

- Hook 从同一个完整 HMI 快照同时读取布局身份、偏移、FULL/SMALL 和卡片目标；
  同索引下 Classic/Sport 或小地图偏移发生变化也会重新握手。
- 每次有效 showUI ACK（包括同卡片模式的导航 suggestUI 刷新）都会失效旧安全区状态，
  重新进行目标／另一索引／目标的有限刷新。普通目标索引变化仍只需直接切换。

每次更新保留请求序号与流代际隔离、ACK 后新解码帧门槛和无新帧超时保护。
主机测试直接调用生产 C 状态及回调，覆盖同索引布局变化、重复快照不重刷、迟到 ACK、
同模式 showUI、偏移变化及无新帧失败；Java 用真实图层控制代码和模拟显示接口，验证
无需 VIEW 按键即可切换卡包坐标，以及内置／加载／拒绝卡包的 Sport 底板策略。

这些验证证明刷新路径和状态保护有效，**尚不能证明手机实际采用了安全区或车辆黑屏已消失**。
车测需记录首次进入 Sport、导航开始、Classic/Sport 往返、大小地图切换和断线重连；
关联日志 `ALT111_VIEWAREA_TARGET`、`ALT111_EVENT_RESULT`、
`ALT111_VIEWAREA_RESULT`、`ALT111_VIEWAREA_FRESH_FRAME` 与控制器布局日志。
REA 包清单、原始 Ghidra 导出、Java 对比及修改前备份保留在 `outputs/v38fix2-analysis/`。

原始成品目录保留不动；交付目录为 `outputs/v41-source-port/`。执行统一入口后生成：

- `sdcard/`：完整 SD 目录，包括通用 Toolbox 基础资源和五个本地重建组件。
- `V4.1-Fix2-Source-Port-SD.zip`：SD 包，解压后内容放在 SD 根目录。
- `V41-source.zip`：当前可发布源码和基线依赖；不包含原车 API JAR、QNX SDK 或逆向原始导出。
- `build/`、`logs/`、`validation.json`、`hmi-api.json`：本次产物、构建与检查证据。
- `SHA256SUMS`：两个 ZIP 的实际 SHA-256。

SD 包的 `PORT-PROVENANCE.json` 逐文件记录来源、哈希、组件依赖、源码输入和参考成品哈希。`CKSUM-CORE.txt` 是五个核心程序的 POSIX cksum；`SHA256SUMS-SD.txt` 是该次打包的完整文件快照。修改配置或自定义包后，其快照校验会变化；运行时配置加载并不要求配置仍匹配发行快照。

## 移植范围

| 部分 | 源码实现与行为 | 主要位置 |
|---|---|---|
| 开机 Logo | 指定 AL111LG1 RGBA 原尺寸居中、黑底、2 秒、原有 550ms 淡出；嵌入 ELF 只读段，不依赖 SD 外置视频 | `mirror_display/assets/logo.rgba`、`tools/build_startup_logo.py` |
| 配置 | 分离 `[card] [screen] [rgi] [siri]`；兼容旧 `[second_screen]`；新键优先；自定义包优先于内置 RGI 设置 | `mirror_display/release/altscreen_config*.sh`、`src/alt_config.*` |
| 第二屏 | 按配置申请等比例分辨率、FPS、物理尺寸；偶数缩放；NV12 帧槽 2MiB 上限；共享完整 HMI 快照决定 viewArea 和手机卡片 | `src/p1404_airplay.c`、`src/alt_config.c` |
| 布局切换 | updateViewArea 请求序号和代际校验；初始切换 kick；ACK 后的新帧门槛；Sport 黑场移动、淡入、超时与连续切换限制 | `src/p1404_cockpit_native.c`、`mirror_display/src/placement_veil.h` |
| HMI | 布局状态、手机通话观察、Siri 短按、地图昼夜、ETA 的 UTC/本地推断、原车导航状态与重连同步 | `hmi/src/com/luka/carplay/` |
| RGI 协议 | 48 字节命令、文字分片提交、扩展字段、布局公告；短写/EINTR/EAGAIN；CLEAR 屏障；重连不重播旧 FRAME_READY | `rgi_renderer/src/protocol.h`、`server.c`、Java `RendererServer` |
| RGI 包 | format=1 原始帧序列和字形图集；format=2 RGIFONT1、玻璃/动态卡片、昼夜渐变、距离滚动、文本过渡、车道与转向图形 | `rgi_renderer/src/rgi_pack.*`、`rgi_font.c`、`rgi_card.*` |
| 安装运行 | V4.1 成品的统一 INSTALL、备份/恢复事务、四模块状态写入、启动与 RGI 守护脚本，附主机验证修正 | `Toolbox/scripts/`、`Toolbox/GEM/mqb-carplayAltScreen.esd` |

表内路径相对于 `Toolbox/carplay_alt_screen/`，最后一行除外。安装策略是 **UNIVERSAL ONLY**；历史 K1004/P1404 直接覆盖方案只保留历史/恢复参考，不能把旧构建说明中的“known first”当成当前策略。

## 逆向依据与边界

分析工作使用 [morluto/rea](https://github.com/morluto/rea) 的 REA 工作流。参考成品的 SHA-256：

| 组件 | 参考 SHA-256 |
|---|---|
| 通用 Hook | `2e4d22282bb9b67fdad8b826c75db83827f139cc73a7ece5d45e25f0711a8f38` |
| Mirror | `d5303ae669c808b9b71980c6652bd5775fd29718668d1608671c781db1b34470` |
| RGI Renderer | `e384413b2f944c1b711ad48c230af0e293acb913e3e5094ae61c3d80101ddc39` |
| HMI JAR | `9dc0a25c395909abe77a5752fae3c950549151e8613b6bc893145f6e27ad091f` |

本地 `outputs/v41-analysis/` 保留 pristine `*-rea-original` 导出、符号/字符串清单、`java-vf-original/`、原源码和运行脚本备份。易读工作副本不是原始证据；不会作为安装内容打包。

RGI 的曲线、转向图形、环岛吸附、车道过渡和动画插值是结合规范与反编译重建的源码，并非恢复出的作者原始源码。现有主机预览能检验布局和状态流转，**不能证明与参考的像素、时序、字体排版和 GPU 混合完全相同**。

HMI 的新增/修改类从 46 个源码文件重新编译，未改动的类沿用仓库已有 `hmi/vendor/carplay_hook-wheel-v25.jar`；两个 ASM 补丁也在构建中重跑。并非 JAR 每个历史类都已从源码重建，继承类的来源缺口见 `hmi/vendor/SOURCES.md`。编译期原车 API JAR 和 3 个桩类不打包进上车 JAR。

## 重建环境

本次使用 Windows PowerShell、WSL Ubuntu 和现有 Docker 镜像：

- Python 3.10+ 与 Pillow（主机 PNG 回放），本机验证使用 Python 3.12.14。
- WSL：clang、clang++、lld、binutils、Java 17+、Docker 客户端/服务。
- Docker：`qnx65-armv7-toolchain:8.5`，内含 QNX 6.5 ARM 编译器、头文件与链接资源。
- JDK 8：用于 ASM 构建工具和主机 JVM 检查。
- Eclipse ECJ 3.33.0：以 `-source 1.3 -target 1.2` 编译车机类。
- 本地已转换的原车 API JAR：本次 `stock-cn-p1002.jar` 的 SHA-256 为 `dd879bb660b3d631caad563304aa9b8a65ab9add5a242a4cc51aebbe58a9cb32`。它只提供编译类路径，不能由此推导 P1002 实车兼容性。

在项目根目录运行（将 `python` 替换为本机 Python 路径亦可）：

```powershell
python -X utf8 Tools/build_v41_port.py `
  --distribution 'C:/Users/Veintc/Downloads/V4.1Fix2' `
  --stock-jar outputs/v41-analysis/stock-cn-p1002.jar `
  --ecj 'C:/Users/Veintc/.codex/tools/rea-v41/ecj-3.33.0.jar' `
  --jdk8 'C:/Program Files/Eclipse Adoptium/jdk-8.0.504.1-hotspot'
```

入口依次构建全部组件、跑回归、校验 Logo/Java API/ELF 导出与依赖，再发布到本项目的 release 位置和新 SD 包。不会连接车机或自动安装。输出目录必须是项目中的**新目录**，已有输出不覆盖；再次构建可用 `--output outputs/v41-source-port-next`。现有 `run_v41_checks.py` 和 `run_rgi_host.py` 的 Windows 主机检查使用名为 Ubuntu 的 WSL 发行版。

成品目录只提供通用 Toolbox 的 apps、Custom/GEM/GEM.jar、菜单和第三方运行资源。五个移植核心程序不从该目录复制，由本次构建产物提供。原生 RGI metadata Hook 基于仓库现有源码重建；它与其他模块分别记录实际哈希。通用 Toolbox 资源自身未在本任务中从源码重建。

重新生成 Logo 资源：

```powershell
python Toolbox/carplay_alt_screen/mirror_display/tools/build_startup_logo.py `
  Toolbox/carplay_alt_screen/mirror_display/assets/logo.rgba `
  Toolbox/carplay_alt_screen/mirror_display/assets/logo_frames.z
```

指定 Logo 的 SHA-256 为 `377bb9cbb220f569b7cdcc1bda9e8fb4007b9d0be6fe1eaf088e31bf780f5808`，尺寸 284×100。生成片段 SHA-256 为 `2aaf16b5f2af8fc482313099174542c480ab15534be5bc88341380a1746b4251`，画布 1440×455，60 帧、30FPS。

## 验证结果的含义

- 四个 ARM 原生 ELF 和 HMI JAR 可重新构建；Hook 导出白名单、ELF 装载布局、QNX 依赖与无 emutls 检查通过。新 RGI 模块无构建警告；旧 `scene/lane_panel.cpp` 的浮点缩窄警告保留在日志中。
- JAR 全部类为 major 46；参考 130 类，重编 126 类。缺的四个 `$1` 占位类未被重编 JAR 引用。公开/受保护接口、继承和接口列表的比较通过；三个非公开差异在 `hmi-api.json` 中保留。
- 原生 ASan/UBSan 检查覆盖配置/HMI 快照、分辨率上限、Sport 遮罩、传输短写/分片/CLEAR/重连和队列溢出。
- RGI 回放覆盖两种包、文字分片、距离滚动、ETA、昼夜去抖、环岛/车道、CLEAR 淡出、无效包、损坏字体、UTF-8 和一万组异常文字命令。PNG 使用 mock GL 记录后由 Pillow 回放，不能替代 QNX GPU 实测。
- Java 在 JDK 8 `-Xverify:all` 下检查状态文件完整性、ETA 推断、上下文优先级和中文/emoji 分片边界。45 个运行脚本通过 shell 语法检查，四模块配置用例通过。
- 从新 Mirror ELF 提取完整压缩片段、逐帧解压，核对嵌入资源一致性、帧数、尺寸、不透明度与原始资源哈希。
- SD 包逐文件校验、五组件 POSIX cksum 与系统 `cksum` 交叉检查、ZIP 完整性检查通过后才写入 `V41_SOURCE_PORT_PACKAGE=PASS`。

以上成功状态由统一入口本次日志确认，不表示车机运行已通过。

## P1002 小白圆点审查版

独立的 P1002 光标接线已基于历史 `LSD.JXE` API 完成 review-only 构建。它通过
Java 1.2 编译、OEM 方法保留、手势/会话/EAL 测试替身和现有 HMI 主机回归；候选
合并 JAR 在 `outputs/p1002-cursor-hmi-merged-20261123-v1/`。该候选没有替换本节
的生产 HMI 产物，也没有进入默认 SD 包，因为真实 P1002 EAL、触摸板事件源、主屏
层级和车辆验收仍缺失。详情见 [P1002 光标接线](P1002-CURSOR-BINDING.md)。

## 实车仍需确认

先确认实际固件 train 通过现有安装器预检，并有完整的原车备份和可恢复路径。这里没有放宽原车备份、固件拒绝或安装事务保护。

待验证包括：冷启动和连续重连、大小地图与 Sport 连续切换、viewArea ACK 后真实画面、手机卡片三个位置、Siri 短/长按与原车语音、来电接听/挂断、隧道昼夜切换、导航改道/停止、第三方 RGI 包和长时间 GPU/内存表现。此前历史版本或其他车型的实车结论不自动适用于此候选包。
