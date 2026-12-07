# 自定义 RGI 转向卡片包 — 格式规范（V4.0 草案）

本规范定义「RGI 自定义包」的目录结构、manifest 清单格式和资源文件约定，让车主/用户可以
自己设计仪表（Virtual Cockpit）上的转向引导卡片——箭头美术、动画、位置、允许出现的界面、
以及距离/路名/剩余距离/到达时间/车道等文字字段的样式——并由本项目的渲染器识别并绘制，
实现类似参考截图（高德风格转向卡：蓝色右转箭头 + 大号“400 米” + “进入滨江大道” +
底部“34.6 公里 / 09:30” + 车道上箭头）的效果。

> **RGI 是独立子系统，不读 config.ini。** 把符合本规范的包放进 SD 卡的 `RGI/` 文件夹即可，
> 程序**自动扫描并加载**，无需任何配置项选择；换包后重启车机即可（每次开机自动同步进车机）。每个包
> **完全自描述**：位置、样式、字段来源、允许/禁止界面、回退策略等所有旋钮都写在包自己的
> `manifest.ini` 里。（`config.ini` 的 `[rgi]` 一节只管内置箭头；检测到自定义包时 RGI 自动开启，`[rgi]` 全部不管。）

- 读者：车主与终端用户（写包的人）＋ 维护者（写加载器的人）。
- 许可：**加载器代码（`rgi_renderer/`、`hmi/`）为 GPL-3.0**；**RGI 包本身是用户自创内容**，
  由作者自行决定许可，不属于本项目完整性/加密校验范围（见下文“完整性”）。
- 本规范是 V4.0 草案，实现进度见文末“实现状态”。
- 两种格式：**格式 1**（§1–§12）把卡片画在仪表原车 KDK 小窗里，美术是预渲染图片；
  **格式 2**（§14）是放在地图区域的半透明“磨砂卡片”，带中文位图字体。

---

## 1. 为什么是这种形式

渲染器 `maneuver_render` 把画面绘制到仪表 **displayable 98**，内容平面固定 **328 × 180 源像素**
（另有 1 行 ECC 注释行，用户不可用），通过 Java 的 **Context 80** 投到仪表（LVDS2）。
渲染器本身**只有带纹理四边形（sprite）和程序化网格**两种绘制能力，**没有内置矢量字体引擎**
（资源里的 TTF 不参与渲染）。因此本格式遵循渲染器真实具备的能力：

- **美术 = 预渲染的 raw RGBA 图片**（和现有 `flag_atlas.rgba` 完全相同的字节布局）；
- **文字 = 位图字形图集（bitmap glyph atlas）**：包自带一张把每个字符画成小图的 RGBA 图，
  加载器按字形坐标把数字/符号一个个贴上去。拉丁数字与符号很小，中文（CJK）量大，见 §7。
- **清单 = INI**：一个极小的 C 解析器（和 Java 1.2）就能解析，无需任何第三方库。

> 不引入新解码器、不跨 GPL/非 GPL 边界链接：加载器只在 GPL 侧（渲染器 + HMI），
> 包只是被读取的数据。与第二屏显示进程、hook 之间仍只经共享内存 / 文件 / 本机端口交换数据。

---

## 2. 目录结构与运行时自动扫描

SD 卡根目录（随覆盖包发布，和 `Toolbox/`、`Custom/` 同级）：

```
RGI/                               ← 就在 SD 卡根目录下
├─ RGI-PACK-SPEC.md             ← 本文件（规范随 RGI 文件夹一起发布）
├─ tools/make_placeholder_assets.pl  ← 生成占位美术的工具
└─ <pack-id>/                   ← 一个包 = 一个目录
   ├─ manifest.ini              ← 清单（必需，完全自描述）
   └─ assets/                   ← 资源（图片、字形图集元数据）
      ├─ arrow_*.rgba
      ├─ glyph_atlas.rgba
      └─ glyph_atlas.ini
```

### 开机同步：SD 卡根 → 车内副本

车机**每次开机**执行一次（在 `rgi_supervisor.sh` 拉起渲染器之前）：

1. 检测 SD 卡（按安装脚本的 SD 探测顺序 `/net/mmx/fs/sda0 … /fs/sdb1`，取含 `Toolbox/` 的那张）。
2. 比对 **SD 卡根目录 `RGI/`** 与车内副本 `/mnt/app/root/carplay-altscreen/RGI/` 的内容
   （逐文件 relpath + QNX `cksum` 指纹）：
   - **一致** → 忽略，不写闪存、不重挂载。
   - **不一致** → 重挂 `/mnt/app` 为可写，删除车内副本，把 SD 的 `RGI/` 复制进车内，恢复只读。
3. SD 上没有 `RGI/`：
   - 卡上有 `Toolbox/carplay_alt_screen`（本项目安装卡）→ 视为不用自定义包：隔 1 秒再确认一次，
     仍没有就删除车内副本（日志 `CONFIG_SYNC … rgi=cleared`），RGI 回到 config.ini `[rgi]` 设置。
     这和从这张卡执行 INSTALL 的结果一致。
   - 别的卡（如普通 MIB2 Toolbox 卡）→ 跳过，沿用现有车内副本（`rgi=no_sd_rgi`）。
4. 无 SD 卡 / 等待 SD 超时 → 跳过，沿用现有车内副本。

渲染器**始终从车内副本运行**（拔卡后仍可用）。整个同步尽力而为，且只影响 RGI 包目录
（用户内容，在 `bin/` 之外、不参与 SHA256 逐字节比对）；任何一步失败都只是保留上一次的车内包，
或回退到内置箭头，**绝不阻塞渲染器、绝不触碰关键二进制**。

### 选包位置

V4.1 起只看**车内副本** `/mnt/app/root/carplay-altscreen/RGI`（开机已按上面的规则与 SD 卡同步）。
开机配置框架在同步之后按下面的规则选出包，写进 `state/rgi.conf`；渲染器只读这个文件，
不再自己扫描文件夹，也不再直接读 SD 卡。

### 多包时的选择规则

在选定的 RGI 文件夹内：枚举其**直接子目录**中含有 `manifest.ini` 的（忽略 `tools/`、`.`/`..`、
隐藏项和散落文件），**按目录名升序（字典序）排序**，依次尝试加载；**取第一个
`[pack] enabled` 不为 0 且通过校验的包**。被禁用（`enabled=0`）或校验失败的包跳过，继续下一个。
车内副本里没有可用包时，RGI 按 config.ini `[rgi]` 设置走（内置箭头或不显示）。

- 想在多包共存时指定用哪个：把不想用的包 `enabled=0`，或用目录名排序（如 `00-mypack`）。
- 包非法 / 缺失 / 尺寸不符 / id 缺失 → 记日志并跳过；没有可用包时按 `[rgi]` 设置，开启时渲染器
  使用内置程序化箭头（当前 V3.8 行为），**绝不崩溃**。

---

## 3. INI 语法（manifest.ini）

- 以 `;` 或 `#` 起始的行是注释；行尾注释不支持（`#` 只在行首）。
- `[section]` 开一节；`key = value`；键名**大小写不敏感**，值两侧空白忽略。
- 值类型：整数；小数用 `.`；布尔 `1/0`、`on/off`、`true/false`；颜色 `#RRGGBB` 或 `#RRGGBBAA`；
  坐标/矩形为逗号分隔整数（`x, y, w, h`）；列表为逗号分隔字符串。
- **未知键、未知节一律忽略**（向后兼容）。重复键后者覆盖前者。
- 解析器要求：无动态内存也能跑（定长缓冲）、不依赖 locale、容错（坏行跳过并计一次 warning）。

---

## 4. 坐标系与布局

- 画布：`328 × 180`，左上角 `(0,0)`，x 向右、y 向下，单位为**源像素**（与 Retina/SSAA 无关）。
- `manifest [card] position`（`top/left/right/custom`）选定一个“卡片框” `x,y,w,h`（见 §6）。
- 卡片框内，所有 `[anim:*]` 图标矩形、`[field:*]` 文本锚点的 `x/y` 都是**相对卡片框左上角**的像素。
- `align=right` 时，`x` 表示文本右边界；`align=center` 时 `x` 为中心。
- 加载器会把越界坐标夹到画布内，并记一次 warning；不因越界崩溃。
- 在仪表上实际可见的裁剪范围由系统的 visible-area 决定（大图/小图不同）。本格式按“卡片框落在
  可见区内”设计；超出可见区的部分会被裁掉。

---

## 5. maneuver（转向类型）集合与美术映射

渲染器交付给卡片的转向类型来自现有链路，**不要自造**。上游 iAP2 的 54 种 ManeuverType 先由
Java `ManeuverMapper` 归一到 BAP 语义，再由 `RendererMapper` 收敛成渲染器真正使用的 **ICON_\*
图标集（10 种）**。包只需对这 10 种（可带方向后缀）提供美术：

| token（manifest `[icons]` 左值） | 含义 | 可带方向后缀 |
|---|---|---|
| `approach` | 接近路口 / 沿路行驶（ICON_APPROACH=1） | 否 |
| `turn` | 普通转向（ICON_TURN=2），用 `exit_angle` 表达角度 | 是 |
| `uturn` | 掉头（ICON_UTURN=3） | 否（方向由 driving_side 决定） |
| `merge` | 并线（ICON_MERGE=4，旧值，iOS 不自动映射） | 是 |
| `exit` | 匝道驶出（ICON_EXIT=5） | 是（.left/.right） |
| `roundabout` | 进环岛（ICON_ROUNDABOUT=6） | 否 |
| `arrived` | 到达（ICON_ARRIVED=7） | 否 |
| `lane_change` | 变道（ICON_LANE_CHANGE=8） | 是 |
| `roundabout_exit` | 出环岛（ICON_ROUNDABOUT_EXIT=9） | 否 |
| `default` | 兜底，上面都没匹配时用 | — |

方向后缀（仅对支持的 token 生效，由渲染器从 BAP direction/exit_angle 推出）：
`.straight .left .right`（渲染器把 slight/sharp 也并入 left/right，见 `RendererMapper`）。
匹配顺序：`token.方向` → `token` → `default`。缺 `default` 且无匹配时，该帧回退内置箭头。

> 提示：V4.0 的位图美术是**按类型取整张图**，不逐度旋转；若要“按真实角度画”，仍走内置
> 程序化箭头（某 token 不在包内而回退内置）。角度字段保留给未来的参数化美术扩展。

---

## 6. manifest.ini 各节（包完全自描述）

### `[pack]`（必需）
| 键 | 必需 | 说明 |
|---|---|---|
| `id` | 是 | 包标识，用于日志/显示；建议与目录名一致 |
| `name` | 否 | 显示名 |
| `format` | 是 | 包格式版本（整数）。加载器只接受它支持的 format，否则拒绝并跳过 |
| `version` | 否 | 作者自定的包版本（如 `1.0.0`），仅用于显示/排错 |
| `author` | 否 | 作者 |
| `enabled` | 否 | `1`（默认）；`0` 时自动扫描跳过本包（多包共存时关掉某个包） |
| `fallback` | 否 | 本包非法/资源缺失时：`builtin`（默认，回退内置箭头）/`hidden`（不绘制） |
| `debug` | 否 | `1` 叠加布局边框与字段占位，便于对位；上车前改回 `0` |

### `[canvas]`（可选，自检用）
`width` / `height`，应为 `328` / `180`。加载器用它校验坐标是否越界。

### `[card]`（必需）
| 键 | 说明 |
|---|---|
| `position` | `top/left/right/custom`：选用哪个卡片框 |
| `anchor_top` `anchor_left` `anchor_right` | 三个位置预设的卡片框 `x,y,w,h` |
| `custom` | `position=custom` 时使用的自定义卡片框 `x,y,w,h` |
| `scale` | 整体缩放（默认 1.0） |
| `opacity` | 整体不透明度（默认 1.0） |

### `[style]`（可选）
`accent_color` `text_color` `unit_color`（`#RRGGBB[AA]`）；`units`（`metric`/`imperial`）；
`glyph_atlas`（字形图集图片相对路径）、`glyph_metrics`（字形坐标 INI，见 §7）。

### `[icons]`（必需）
`token[.方向] = anim_名`，见 §5。右值指向某个 `[anim:anim_名]` 节。

### `[anim:<名>]`（每个被引用的动画一节）
| 键 | 说明 |
|---|---|
| `frames` | 资源文件路径（raw RGBA8888，左上原点，多帧首尾相接） |
| `frame_w` `frame_h` `frame_count` | 单帧尺寸与帧数（`frames` 文件大小必须 = `frame_w*frame_h*4*frame_count`，否则该包非法） |
| `fps` | 帧率；`0` 表示静态单帧 |
| `loop` | `1` 循环、`0` 播到末帧停住 |
| `fade_in_ms` `fade_out_ms` | 出现/消失淡入淡出毫秒（0 = 立即） |
| `x` `y` `w` `h` | 图标在卡片框内的放置矩形（卡片相对像素）；图片按 `w×h` 缩放贴入 |

动画模型（加载器可实现的最小集）：**帧序列播放** + **整体淡入淡出** + **缩放贴图**。
不提供任意关键帧/缓动曲线；需要复杂动画就多给几帧 `frame_count`。

### `[field:<名>]`（文本/数据字段，字段名固定）
固定字段名：`distance` `road_name` `remaining` `eta` `lane`。
| 键 | 说明 |
|---|---|
| `show` | `1/0`，是否启用该字段 |
| `draw` | **由谁绘制**：`pack`（卡片内用字形图集画）/`bap`（交原车底部信息栏）/`off`（不显示） |
| `source` | 取值来源 token（见 §8） |
| `format` | 内置格式化器：`metric_distance` `imperial_distance` `clock_hm` `duration_hm` `raw` |
| `x` `y` `w` `h` | 锚点/包围盒（卡片相对像素）；文本字段常用 `w` 限宽、`overflow` 处理超长 |
| `size` | 字形缩放倍数（相对图集原始字高） |
| `color` `unit_color` `dim_color` | 颜色 |
| `align` | `left/center/right` |
| `overflow` | `clip/ellipsis`（仅限宽字段） |
| `unit_near` `unit_far` | 近/远距离单位标签文本（如 `m`/`km`） |
| `style` | 仅 `lane` 用：`up_arrows` 等车道样式 |

### `[contexts]`（可选）
`allow` = 允许显示卡片的界面白名单（留空=不限制）；`deny` = 黑名单（优先级最高）。见 §9。

---

## 7. 字形图集（bitmap glyph atlas）

因为渲染器没有矢量字体，文字靠「把每个字符预渲染成小图、运行时按坐标拼贴」。

- `glyph_atlas`：一张 raw RGBA8888 图，白色（或任意色）字形 + 透明背景；绘制时按 `color` 着色。
- `glyph_metrics`：INI，列出每个字形在图集里的像素坐标与步进：

```ini
[atlas]
width=360
height=32
cell_h=28            ; 字形标准高度（size=1.0 时的字高）
[glyphs]
; 键=字符（空格写 space），值= x, y, w, h, advance（图集像素）
0=2,2,20,28,24
...
:=242,2,20,28,24
space=338,2,20,28,24
```

- **拉丁数字/符号**（`0-9 : . - /` 空格）很少，示例包已内置（见 `tools/make_placeholder_assets.pl`）。
  足够画出距离数值、`09:30`、`34.6`、`km` 等。
- **中文/CJK 路名**字符集巨大，不可能全量图集。两种做法：
  1. **（默认、推荐）字段 `draw = bap`**：路名仍交原车底部信息栏绘制（支持中文、已实车验证）；
     卡片内不画路名。示例包即如此。
  2. **自带 CJK 图集**：把需要的 CJK 字形加进 `glyph_atlas`/`glyph_metrics`，并把路名字段改
     `draw = pack`。加载器对图集里查不到的字符用 `.notdef`（缺字）占位，不崩溃。
- 单位 `米/公里/分钟` 同理：latin（`m/km/min`）直接可画；中文单位需加进图集。

---

## 8. 数据源（live RG 数据）

卡片的动态内容复用现有 19800 导航数据流。Java `RouteGuidance.State` 已持有全部字段，
加载器把它们作为“卡片字段流”发给渲染器（见 §10 数据流与 §11 协议）。`source` 取值 token：

| token | 含义 | 来自 State |
|---|---|---|
| `dist_maneuver` | 到下一转向点距离（米） | `distManeuverM` |
| `dist_dest` | 到目的地剩余距离（米） | `distDestM` |
| `eta_clock` | 预计到达**时刻**（本地 HH:MM） | 由 `etaSeconds` + 车机时钟换算 |
| `time_remaining` | 剩余**时长**（秒） | `timeRemainingSeconds` |
| `maneuver_road` | 下一段/目标路名 | `mName[]` / `mAfterRoad[]` |
| `current_road` | 当前路名 | `currentRoad` |
| `lane_guidance` | 车道引导（箭头/高亮车道） | 现有 CMD_LANES_* 车道流 |

格式化器：`metric_distance`（<1000 用 `unit_near`，否则按 `unit_far` 并保留一位小数，如
`34.6`）；`clock_hm`（`HH:MM`）；`duration_hm`（`1h 20min` / `20min`）；`raw`（直接数字）。

---

## 9. 允许/禁止出现的界面（上下文）

“界面/上下文”指仪表当前的显示场景。包用 `[contexts]` 的白/黑名单表达“哪里能显示、哪里不要显示”：

可用上下文值：`bigmap`（FULL 第二屏大地图）、`smallmap`（SMALL 小地图）、
`classic_big` `classic_small` `sport_big` `sport_small`（布局 × 大小的细分）、
`phonecall`（电话页）、`startup`（开屏）。

- **最终判定** = `pack.allow − pack.deny`（`allow` 留空视为不限制；`deny` 优先级最高）。
- “这里不要显示”即把该上下文放进 `deny`；命中禁止时卡片不绘制（等同本帧 CLEAR）。
- 当前上下文由 Java HMI 已知（Classic/Sport、FULL/SMALL、是否电话页等），随字段流下发给渲染器。

---

## 10. 数据流（端到端）

```
iPhone iAP2 RouteGuidance
  → libcarplay_rgi_meta.so (TCP 19810)
    → Java CarplayBus → RouteGuidance.State（maneuver/距离/路名/ETA/车道/当前上下文）
      → RendererServer (TCP 19800)
         ├─ 既有：CMD_MANEUVER / CMD_LANES_* / CMD_PROGRESS / CMD_VISIBLE_AREA
         └─ 新增：CMD_RGI_FIELDS（数值字段+上下文）/ CMD_RGI_TEXT（可选文本分片）
            → maneuver_render
               ├─ 启动时：自动扫描 RGI 文件夹（SD 优先，内部副本兜底）→ 载入第一个可用包
               └─ 每帧：按 maneuver → [icons] 选动画贴图；按 [field:*] 的 draw/source/format
                        用字形图集绘制数值；按上下文判定是否显示 → displayable 98 → Context 80 → 仪表
```

要点：
- **不读 config.ini。** 开机时配置框架按本规范的规则选出一个包（写入 `state/rgi.conf`），渲染器启动时加载这个包及其资源（可选运行时重载，见 §12）；实时数据仍逐帧经 19800 下发。
- 加载器是渲染器内部（GPL 侧）的新模块，不改变现有 hook / 显示进程 / 边界。
- 字段的 `draw`（`pack|bap|off`）由**包清单**决定：卡内画、还是交原车底部信息栏（现状）、还是不显示。

---

## 11. 新增 TCP 协议（19800，48 字节定长包）

在现有命令（0x01–0x0e）之外新增（加载器与 HMI 共同实现）：

- `CMD_RGI_FIELDS = 0x10`：一包携带数值字段与当前上下文——
  `dist_maneuver_m`(u32) `dist_dest_m`(u32) `eta_minutes_local`(u16) `time_remaining_s`(u32)
  `context_id`(u8) `valid_flags`(u8)，以及格式 2 用的底条转向 `strip_icon`(u8)
  `strip_direction`(i8) `strip_exit_angle`(i16，整度，负数为左；`valid_flags` bit4 表示有效)。
  全部大端。数值短，48 字节足够，无需分片。
- `CMD_RGI_TEXT = 0x11`：UTF-8 文本分片——
  `field_id`(u8) `total_len`(u16，0 = 清空) `offset`(u16) `chunk_len`(u8，≤ 40) `bytes[...]`；渲染器按
  `field_id` 重组，最后一片到齐才生效，乱序或超长（> 191 字节）丢弃。目前只给格式 2 的包发：
  `3` = 转向说明（如“保持直行”），`4` = 底条路名（如“文府北路”）。
- `EVT_RGI_LAYOUT = 0x84`（渲染器 → Java，开机后在 `EVT_READY` 之后发送，重连时重发）：
  `kind`(u8：0 = 原车 328×181 KDK 位置，2 = 磨砂卡片) `win_w`(u16) `win_h`(u16)，
  再依次给经典大 / 经典小 / 运动大 / 运动小四个布局各 5 字节：`flags`(u8：bit0 已设置，bit1 隐藏)
  `x`(i16) `y`(i16)，即窗口左上角在仪表画面上的位置。Java 按它摆放 displayable 98，
  由渲染器载入的包统一说了算，Java 不再自己解析清单。

> 这些是对既有 48 字节协议的**纯增量**，不改旧命令，旧渲染器忽略未知命令即可。

---

## 12. 版本、校验与容错（绝不崩溃）

加载器加载每个候选包时按顺序校验，任一失败 → 记一条 `PHASE=RGI_PACK_LOAD result=REJECT reason=...`
日志并跳过该包（扫描继续下一个）：

1. 子目录含 `manifest.ini` 且能解析；
2. `[pack] id` 非空；`[pack] enabled` 不为 0（为 0 记 `skip=disabled` 并跳过）；
3. `[pack] format` 在加载器支持范围内；
4. 每个被 `[icons]` 引用的 `[anim:*]` 存在，且资源文件大小 == `frame_w*frame_h*4*frame_count`；
5. `[style] glyph_atlas`/`glyph_metrics` 能读且尺寸自洽（仅当有 `draw=pack` 的文本字段时才需要，否则只记 warning）；
6. 坐标越界只夹取 + warning，不算致命。

没有通过校验的包时，RGI 按 `[rgi]` 设置，开启时渲染器使用内置程序化箭头。被选中的包若 `fallback=hidden`，
则在该包自身不可绘制时不画（而非回退内置）。

- **包是用户可编辑内容，不做防篡改/签名校验**（刻意如此）。完整性校验只针对 `bin/rgi/` 的 prebuilt。
- 格式演进：`[pack] format` 升级表示不兼容变更；加载器维护“支持的 format 列表”。向后兼容的新增键
  用“未知键忽略”消化，不升 format。
- 运行时重载（可选）：加载器可在收到特定调试命令或检测到 SD 卡变更时重新扫描；失败则保持上一个
  有效包；不得在重载失败时黑屏。

---

## 13. 实现状态（V4.0 草案）

- 本规范、示例包（含占位美术与字形图集）为**已交付**；`config.ini` 不再与 RGI 相关。
- 加载器与渲染链路**已接入**：
  - `rgi_renderer/src/rgi_pack.h` / `rgi_pack.c`：RGI 文件夹自动扫描（SD 候选挂载点 + 内部副本 +
    开发本地）、按目录名升序取第一个 enabled 且校验通过的包、INI 解析、包模型、校验、
    maneuver→动画查找、原始 RGBA 加载+尺寸校验、字形元数据、数值格式化器均已实现。
  - `rgi_renderer/src/protocol.h`：新增 `CMD_RGI_FIELDS` / `CMD_RGI_TEXT` 定义。
  - `rgi_renderer/src/main.c`：启动时调用 `rgi_pack_scan_and_load()`，命中有效包后由 `rgi_card_gl_upload()`
    把贴图/字形图集上传为 GL 纹理，命令循环中 `CMD_RGI_FIELDS` 分发喂入实时数值与上下文字段，
    每帧由 `rgi_card_draw()` 真正把贴图 + 字形绘制到 GL；无有效包时回退到内置程序化箭头（`maneuver_draw`）。
  - `hmi/.../routeguidance/RgiCardFields.java`：把 State 数值字段 + 上下文编码成 `CMD_RGI_FIELDS` 下发（Java 1.2）。
  - `mirror_display/release/rgi_supervisor.sh`：每次开机把 SD 根目录 `RGI/` 与内部副本
    `/mnt/app/root/carplay-altscreen/RGI/` 比对，不一致时同步，渲染器随后从内部副本运行。
- **格式 2（磨砂卡片）已接入（2026-11-01，待实车验证）**，见 §14：
  - `rgi_renderer/src/rgi_font.c`：RGIFONT1 位图字体（按需读取字形）；`rgi_glass.c`：卡片绘制；
    `rgi_pack.c`：格式 2 各节解析与校验；`main.c`：开机先扫描包再建窗口（窗口 = 卡片画布），
    `CMD_RGI_TEXT` 重组，`EVT_RGI_LAYOUT` 上报布局。
  - `hmi/.../RendererServer.java`：收 `EVT_RGI_LAYOUT`、发 `CMD_RGI_TEXT`；`BAPBridge.java`：转向说明 / 底条路名 /
    底条转向，有磨砂包时不发 BAP RGStatus（仪表 KDK 黑框不弹出）；`ClusterLayerController.java`：按布局把
    displayable 98 摆到地图区，换布局时先隐藏 0.6 s 再淡入，不跟随 FctID44。
  - 示例包 `RGI/glass-card/`（单独打包发布，不随 SD 卡主包），字体工具 `RGI/tools/make_glyph_font.py`。
- **后续增强（需容器内构建 + 实车验证）**：真正的背景模糊（需要地图像素，放在第二屏显示进程里做）、
  按角度参数化美术等。

---

## 14. 格式 2：磨砂卡片（`[pack] format = 2`）

格式 1 把卡片画在仪表原车 KDK 小窗（328×180）里。格式 2 换一种思路：**渲染器窗口本身就是一张卡片**，
由 Java 按布局摆到仪表的**地图区域**里，卡片下面就是 CarPlay 地图，原车 KDK 黑框不再弹出。

```
┌──────────────────────────┐
│  ↰   ↑   ↑   ↱           │  车道（手机发车道信息时才出现，没有就收起）
│  100 米                   │  到下一个路口的距离
│  保持直行                  │  转向说明：手机给的描述；没给就按转向类型生成“右转”“直行”等
│▒ ↱ 文府北路 ▒▒▒▒▒▒▒▒▒▒▒▒▒│  底条：这次转向要进入的道路（手机没给就用下一个转向的道路）
└──────────────────────────┘
```

外观：半透明着色底板 + 顶部高光 + 1 px 浅色描边 + 外阴影，地图透过底板可见。真正的背景模糊需要
地图像素，渲染器拿不到，留给以后在第二屏显示进程里做；目前靠底板透明度控制“磨砂感”。

### 目录

```
RGI/<pack-id>/
├─ manifest.ini
├─ <name>.font          ← RGIFONT1 位图字体（make_glyph_font.py 生成）
└─ FONT-LICENSES.txt    ← 字体许可（自己负责）
```

### 各节（未写的键用括号里的默认值）

| 节 | 键 | 说明 |
|---|---|---|
| `[pack]` | `id` `format=2` `enabled` | 同格式 1 |
| `[layout]` | `size = 宽, 高` | 渲染器窗口（卡片画布）大小，64–720 × 48–480，必须放得下 `inset + card_width` |
| | `inset` (8) | 卡片在画布里的边距，留给外阴影 |
| | `card_width` (264) | 卡片宽度（缩放 1.0 时） |
| | `classic_big` `classic_small` `sport_big` `sport_small` | `x, y[, 缩放]`：该布局下画布左上角在仪表画面（1440×540）上的位置，缩放 0.2–2.0；写 `hidden` 表示不显示；不写也不显示 |
| `[panel]` | `radius` (18) `padding` (18) | 圆角半径、内边距 |
| | `color` `highlight` `highlight_h` `border` `strip` `shadow` | 底板色、顶部高光色与高度、描边色、底条色、外阴影色（`#RRGGBBAA`） |
| `[lanes]` | `show` (true) `height` (52) `icon` (36) `step` (52) `active` `inactive` | 车道行；车道多时自动缩小间距和图标 |
| | `stretch` (0) | 箭杆额外加长（箭头单位，0–24，25 单位 = `icon` 像素）；箭头总高变成 `(25 + stretch) / 25 × icon`，`height` 要放得下。同一车道有掉头和其他方向时，掉头画成靠近箭杆底部的小弯钩，不和左转、直行的箭头重叠 |
| `[distance]` | `style` (0) `height` (50) `color` `unit_style` (0) `unit_scale` (0.62) `unit_m` (米) `unit_km` (公里) | 数字和单位共用一条基线；1 公里以上显示一位小数 |
| `[action]` | `style` (1) `height` (40) `color` | 转向说明，超长显示省略号 |
| `[next]` | `show` (true) `style` (1) `scale` (0.86) `height` (36) `icon` (22) `color` | 底条：转向图标 + 路名 |
| `[font]` | `file` | 字体文件（相对包目录） |
| `[daynight]` | `mode` (auto) | 白天 / 黑夜外观：`auto` 跟随地图，`day` 永远白天，`night` 永远黑夜（见下文） |
| `[icon]` | `show` (false) `size` (60) `color` `dim` | 转向图形（见下文“转向图形”）：`show = true` 时在距离 + 转向说明右边加一个大转向图（`size` = 图形框高度，24–120 px，缩放 1.0 时）；`color` = 图形的路线颜色（默认 `[next] color`），`dim` = 图形里环岛、其他路口、主路等陪衬的颜色（默认 `color` 的 40 % 透明度），底条小图标也用这个 `dim` |
| 各节 | `<键>_night` | 黑夜用的颜色：`[panel]` 的 `color_night` `highlight_night` `border_night` `strip_night` `shadow_night`，`[lanes]` 的 `active_night` `inactive_night`，`[distance]` `[action]` `[next]` `[icon]` 的 `color_night`，`[icon]` 的 `dim_night`。不写的键黑夜也用白天的颜色（`[icon]` 两项都没写时跟着 `[next]` 的白天 / 黑夜颜色走） |

`style` 是字体文件里的样式编号（生成时命令行上的顺序）。只能在行首写注释，值后面不能跟注释。

### 白天 / 黑夜（2026-11-05，待实车验证）

- **识别**：Java 读原车手机互联模块自己的请求（`terminalmode.NightDayModeHandler.getRequestedNightMode()`）。
  原车就是拿这个值（车机显示屏的白天 / 黑夜设计，`DSIGeneralVehicleStates.updateDisplayDayNightDesign`）
  通知 iPhone 切换 CarPlay 地图的白天 / 黑夜，所以卡片和地图跟的是同一个信号。每 0.5 s 读一次，变了就用
  `CMD_DAYNIGHT`（0x12，payload[0]：0 未知 / 1 白天 / 2 黑夜）发给渲染器，渲染器重连时重发。
- **切换**：第一次拿到的状态直接生效；之后状态变了要**持续 1.5 s** 才切（进出隧道、大灯闪一下不跟着变），
  再用 0.5 s 淡入新颜色。不知道状态时（刚启动、读不到）按**白天**显示。
- **没写 `_night` 键的包**：黑夜和白天完全一样，外观和以前一样。
- **手动固定**：iPhone 设成"始终使用深色地图"、或地图 App 自己固定了白天 / 黑夜时，地图不再跟车机走，
  这时用 `[daynight] mode = night`（或 `day`）把卡片固定住。
- 日志：渲染器 `PHASE=RGI_PACK_DAYNIGHT mode= night_keys=`（加载时）、`rgi-glass: daynight car=`（收到）、
  `PHASE=RGI_DAYNIGHT look= car= mode= reason=first|hold|pack`（真正切换）；HMI `[CP/W] DayNight: DAYNIGHT map=`。

### 字体（RGIFONT1）

渲染器没有矢量字体引擎，所以中文用预先烘焙好的 4 bit 位图字体，只读索引，字形用到时才从文件读：

```
python3 RGI/tools/make_glyph_font.py \
    --latin LiberationSans-Regular.ttf --latin-bold LiberationSans-Bold.ttf \
    DroidSansFallbackFull.ttf glass_card.font 44b:digits 28:gb2312
```

`digits` = 数字和距离单位，`gb2312` = ASCII + 中文标点 + 全部 6763 个 GB2312 汉字（约 2.5 MB）。
ASCII 用拉丁字体，其余用中文字体；中文字体缺的字（如 Droid 没有“…”）自动改用拉丁字体，两边都没有的跳过。
示例包的字体由 Droid Sans Fallback（Apache-2.0）和 Liberation Sans（SIL OFL 1.1）生成，许可见包内 `FONT-LICENSES.txt`。

### 校验（任一失败 → 跳过该包，`PHASE=RGI_PACK_LOAD result=REJECT reason=...`）

`layout_size`（画布尺寸越界）、`layout_card_width`（卡片放不下）、`font_missing` / `font_rejected`
（字体缺失或损坏）、`font_style_missing`（引用了字体里没有的样式）。

### 数据来源

| 卡片内容 | 来源 |
|---|---|
| 车道 | iAP2 车道指引（和内置箭头的车道面板同一份数据） |
| 距离 | `CMD_RGI_FIELDS.dist_maneuver_m` |
| 转向说明 | `CMD_RGI_TEXT` 3：iAP2 ManeuverDescription；为空时 Java 按转向类型生成短语 |
| 底条路名 | `CMD_RGI_TEXT` 4：当前转向的 AfterManeuverRoadName；为空时取下一个转向的 |
| 底条图标 | `CMD_RGI_FIELDS` 的 strip 字段（底条路名所属转向的类型和角度） |
| 大转向图（`[icon] show`） | 当前转向的完整数据（类型、角度、行驶侧、路口各条路的角度） |

### 转向图形（2026-11-05，待实车验证）

底条小图标（以及打开 `[icon] show` 后的大转向图）不再只有方向箭头，按转向类型画不同的图形。
路线（要走的那条）用图形颜色画，带和原来一样的箭头；环岛、其他路口、主路这些陪衬用 `dim` 颜色画
（默认是路线颜色的 40 % 透明度：白天黑色路线配灰色陪衬，黑夜白色路线配半透明白色）。
方向约定：角度正 = 右；环岛按行驶侧转：右侧通行（中国、欧洲大陆）逆时针，左侧通行（英国、香港等）顺时针。

| 转向 | 图形 |
|---|---|
| 直行 / 偏 / 转弯 / 急转 / 掉头 | 和原来完全一样的方向箭头（像素不变）；大转向图上，路口的其他路（手机给的路口角度）画成灰色短线 |
| 环岛 | 灰色圆环，从下面进环，沿行驶方向绕到出口角度出环，出口带箭头；大转向图上，环岛的其他出口画成灰色短线（底条没有路口数据，只画环 + 出口） |
| 驶出环岛 | 和内置箭头一样的“半个环 + 出口”：灰色的环只画远端约 3/4，车过来的那一侧（右侧通行在右下，左侧通行在左下）留空；路线从下面进到留空处，沿环走最后一段（右侧通行逆时针，左侧通行顺时针），再向外（右侧通行向右上，左侧通行向左上）驶出 |
| 高速出口 | 灰色主路直行，路线从主路分出去拐向出口一侧 |
| 汇入 | 路线从旁边的匝道过来，汇进灰色主路后向前 |
| 变道 | 路线 S 形跨过灰色虚线进入左 / 右边的车道 |
| 到达 | 目的地图钉，立在灰色道路尽头；目的地在左 / 右边时，图钉画在道路的那一侧 |

- 出口编号不画：手机给的路口角度包括只能进不能出的路，算不准“第几个出口”；转向说明里手机自己会写。
- 环岛出口角度离路口某条路不到 30° 时对齐到那条路（和内置箭头一样，只对 CarPlay 真实路口角度）；
  掉头出口画在入口左边（右侧通行）/ 右边（左侧通行），不和入口重叠。
- 底条的转向数据里没有行驶侧，用当前转向的行驶侧；驶出环岛的方向本身就是行驶侧。
- 大转向图打开后，距离和转向说明的可用宽度减去图形那一列（`size` × 1.12 + 8 px），长的转向说明会更早出现省略号。

### 运行时

- 有磨砂包时 RGI 自动开启（`config.ini` 的 `[rgi]` 全部不管，和格式 1 一样）。
- Java 不给仪表发 BAP RGStatus，所以仪表的 KDK 窗口和黑框不弹出；底部信息条（FctID 19 路名 + ETA）照常。
- 卡片显隐只看 CarPlay 是否在导航，不看 FctID44；切换布局时先隐藏，0.6 s 后在新位置淡入。
- 示例包位置：经典大 / 运动大在左上（仪表左侧转速表上方），经典小在小地图左上角（缩放 0.8），运动小不显示。
  运动大的位置是按经典大估的，需实车确认。

## 15. 灵动卡片：格式 2 + `[motion]`（v2，2026-11-05，待实车验证）

格式 2 的包加上 `[motion] enable = true`，就换成**左右版式**，并启用动画和平时的状态动画：

```
   ( 箭头 )   350 米          距离（大字；到达时显示到达时刻）
   ( 进度环 ) 右转            转向说明
              天府大道        道路名（到达时显示目的地）
              19:41 到达      到达时间（只有剩余时间时显示“剩余 12 分钟”，都没有就不占位）
   ───────────────────────
     ↰   ↑   ↑   ↱           车道（有车道时才出现，卡片平滑变高 lanes.height）
```

不写 `[motion]`（或 `enable = false`）的包外观和以前**逐字节一样**。示例包：`RGI/glass-motion`
（和 `glass-card` 同一个字体文件；RGI/ 里只放其中一个，多个包按文件夹名取第一个）。
卡片高度只随车道行变化；文字列按实际有内容的行垂直居中，行出现或消失时平滑移动。
转向说明里已经包含路名时（如“进入无名道路”和“无名道路”），路名行不再显示，避免同样的内容上下显示两层。

### 键（未写的键用括号里的默认值；毫秒都夹在 0–2000，写 0 关闭这一段）

| 节 | 键 | 说明 |
|---|---|---|
| `[motion]` | `enable` (false) | true：左右版式 + 动画 |
| | `easing` (soft) | `soft`：到达类用 quint 缓出（长尾、收得柔），移动用 cubic 缓入缓出，徽章用 3% 以内的轻回弹；也可写 `sine` `cubic` `quart` `quad` `linear`；写错按 `soft` |
| | `card_in_ms` (560) | 开始导航：卡片淡入、上浮 10 像素、97%→100%；徽章轻弹出现，箭头在 25% 处开始画，四行文字从 32% 起依次进入 |
| | `card_out_ms` (420) | 导航结束（CLEAR）：文字从下往上依次离场，箭头和进度环淡出，卡片淡出、下沉 6 像素、缩到 97% |
| | `draw_ms` (900) | 新箭头沿行驶方向画出，头部跟着笔尖长出，笔尖带一道柔光 |
| | `morph_ms` (720) | 换路口：箭头按弧长逐点弯成新形状，徽章轻轻鼓一下（3.5%） |
| | `fade_ms` (420) | 一行文字变化：旧的上移约 1/5 行高并淡出，新的从下方约 1/3 行高升入（交叠） |
| | `stagger_ms` (70, 0–300) | 同一次过渡里相邻元素的错开时间（文字行、车道） |
| | `roll_ms` (320) | 距离：位数和单位不变时变化的数字像里程表一样滚动（在文字行里裁剪），否则整体交叉淡变 |
| | `lane_ms` (440) | 车道行展开 / 收起（卡片高度），车道从左到右依次浮现；换车道信息时逐个交叉淡变 |
| | `ambient` (true) | 平时的状态动画总开关；false 时卡片静止就完全不刷新 |
| | `ambient_fps` (12, 1–15) | 状态动画的帧率上限 |
| | `progress` (true) | 进度环：徽章外圈随距离填满，平滑跟随（到达时填满） |
| | `progress_min_m` (300) `progress_max_m` (2000) | 每段路的满刻度 = 本段起始距离，夹在这两个值之间 |
| | `flow_period_ms` (6500, 0–60000) `flow_ms` (1500, 0–5000) | 流光：每隔一段时间一道柔光沿箭头从根部流到尖端（0 关闭；周期至少比一次长 0.5 秒） |
| | `breath_m` (200, 0–2000) `breath_ms` (1800, 400–6000) | 呼吸：距离小于 `breath_m` 时外圈光晕缓慢呼吸，越近越快（最快到 65% 周期）；0 关闭 |
| `[hero]` | `size` (96, 32–200，且不超过卡片宽的一半) | 徽章直径（像素，缩放 1.0 时） |
| | `gap` (14, 0–60) | 徽章和右边文字列的间距 |
| | `arrow` (0.64, 0.3–0.9) | 图形大小占徽章的比例：每种箭头（含粗细和箭头头部）外框的最长边都等于它，外框中心对准徽章中心（换路口变形的每一帧也一样）；出环岛、出口、汇入、变道、到达按整个图形（含淡色路网和定位针）的外框，规则相同；环岛按环心对准徽章中心（见下面“转向图形”） |
| | `width` (3.6, 1.5–6.0) | 箭头粗细（箭头高 = 25 个单位） |
| | `ring_width` (3, 0–10) | 进度环粗细，0 = 不画环（也没有呼吸光晕） |
| | `color` `shadow` `sweep` `plate` `ring_track` `ring` `glow` | 箭头、箭头投影、流光、徽章底盘、环轨道、进度环、呼吸光晕的颜色 |
| | 以上各键加 `_night` | 黑夜颜色，和 §14 的 `_night` 键一样跟随白天 / 黑夜淡变；不写用白天的 |
| | `dim` `dim_night` | 转向图形里的淡色路网（环岛的环、其他路口、继续向前的主路、变道虚线、到达时的路）；不写时 = 箭头颜色（`color` / `color_night`）透明度的 40%，和磨砂卡片 `[icon] dim` 的规则一样；只写 `dim` 时黑夜也用它 |
| `[eta]` | `show` (true) `style` (1) `scale` (0.62) | 到达时间行（字体样式、缩放） |
| | `color` `color_night` | 颜色 |
| | `suffix` (到达) `remain` (剩余) `minutes` (分钟) | “19:41 到达” / “剩余 12 分钟” 的文字 |
| | `remaining` (false) | 同一行左边加剩余里程，到达时间靠右（“12.3公里  19:41 到达”）；单位用 `[distance]` 的 `unit_m` `unit_km`；到达路段不显示。行宽有限，建议同时把 `scale` 调到 0.58 左右 |
| `[lanes]` | `shadow` `shadow_night` | 车道图标下面的柔和底影（让白色车道在浅色地图上也看得清） |
| `[distance]` | `scale` (0.86) | 距离文字缩放（只在灵动版式下用） |
| `[action]` | `scale` (0.82) | 转向说明缩放（只在灵动版式下用） |

其余各节（`[layout]` `[panel]` `[lanes]` `[distance]` `[action]` `[next]` `[font]` `[daynight]`）和 §14 相同
（`[next]` 的 `style` `scale` `color` 用于道路名行）。`[layout] size` 要放得下**有车道时**的卡片和阴影：
`inset × 2 + max(size, 文字列高) + padding × 1.6 + lanes.height`，示例包为 304×188。

### 运行时

- 过渡进行时渲染器逐帧绘制（卡片显示在 CarPlay 地图上时每秒 15 帧，和镜像显示进程共用 GPU；动画按时间计算）。
- 过渡之间只有状态动画请求帧（`rgi_glass_ambient_due`，不超过 `ambient_fps`）：进度环在移动、流光进行中、
  呼吸区内。`ambient = false`、布局隐藏、导航结束后都不请求。主机上按 main.c 的调度回放：巡航约 7 帧/秒、
  最后 200 m 约 11 帧/秒、停着不动约 2 帧/秒（只有流光）；`ambient = false` 时停着不动 0 帧。
- 卡片静止了一段时间后的第一次变化，过渡从头开始播放，不会一下跳到终点。
- 开始导航时用卡片自己的淡入代替渲染器全局淡入；导航结束时先播放淡出再变透明。
- 到达时间来自手机的 RouteGuidance（`eta_minutes_local`，车机本地时间）；没有时退到剩余时间，都没有就不显示这一行。
  目的地名取到达路口那一条的道路名（手机没给就不显示）。
- 日志：加载时 `PHASE=RGI_PACK_MOTION enable=1 layout=split easing= card_in= ... ambient= fps= progress= flow= breath= hero= arrow= eta=`；
  导航结束时 `rgi-glass: PHASE=RGI_MOTION_CARD_OUT ms=`；布局切换 `rgi-glass: context=N shown|hidden ... motion=2`。
- 到达终点后卡片静止时不再请求任何帧（v2 在终点停着时每秒 15 帧一直刷新：流光在终点不出现，但它的排期一直在等）。

### 转向图形（2026-11-05，待实车验证）

徽章里的图形按机动类型分族（`glyph_family()`，和磨砂卡片共用）。蓝色 = 要走的路线（`[hero] color`，粗细、箭头头部、
投影和流光与 v2 箭头相同）；淡色 = 路网（`[hero] dim`，默认箭头颜色 40% 透明度）。淡色的各段互不重叠，半透明也没有接缝。

| 类型 | 图形 | 出现时的动画 |
|---|---|---|
| 转弯 / 直行 / 掉头（`ICON_TURN` `ICON_APPROACH` `ICON_UTURN`） | v2 箭头，不变（没有路口信息时和 v2 逐像素一致）。`ICON_TURN` / `ICON_APPROACH` 带路口信息（`junction_angles`）时，其余路口是箭头后面的淡色短路段：从箭头边缘开始、向外淡出、不超出底盘；箭头自己的路和来路不画；掉头不画 | v2 的画出动画；路口短路段在前 60% 依次长出 |
| 环岛 `ICON_ROUNDABOUT` | 淡色环在徽章正中，路线从下方进环，按行驶方向绕行（右侧通行逆时针，左侧通行顺时针），从选中的出口带箭头头部出环；其他路口为淡色短路段。出口角度像内置渲染器一样吸附到 30° 以内最近的路口（`bap_geometry` 时不吸附）；绕行角度限制在 45°–300°（掉头不会压在进口上）。**不显示第几出口**：iAP2 没有这个数，路口列表含单行的入口且不保证完整，算出来的序号不可靠，转向说明文字里已经有 | 环从进口处按行驶方向画一圈，经过哪个路口哪个路口就长出来；路线随后从进口沿环“扫”到出口，箭头头部跟着笔尖 |
| 出环岛 `ICON_ROUNDABOUT_EXIT` | 淡色约 3/4 个环（车来的一侧左下方敞开），路线沿环从下方绕到右侧（左侧通行在左侧），然后向外斜 45° 离开 | 环先画出，路线沿环画过去再离开 |
| 出口 `ICON_EXIT` | 主路淡色继续向前，路线在中途向出口一侧分出（40°） | 主路先向上长出，路线沿主路画出后“剥离”出去 |
| 汇入 `ICON_MERGE` | 路线从主路旁的匝道上来，弯进主路后继续向前；主路淡色，来车一侧下端淡出（`direction` 1 = 向右汇入，和内置渲染器一样） | 主路淡入；匝道从更外侧滑进来并接上主路 |
| 变道 `ICON_LANE_CHANGE` | S 形路线跨过淡色车道虚线进入旁边车道 | 虚线从下往上出现；路线先直着画出，再平滑地“挪”到旁边车道 |
| 到达 `ICON_ARRIVED` | 定位针：直行时立在淡色道路的尽头；`direction` 为左 / 右时在道路的那一侧（道路继续向前） | 道路画出，定位针从上方落下、轻弹着落，针尖处散开一圈涟漪 |

换图形时：同一族的箭头之间按 v2 变形；**同一环岛换了出口**（哪怕方向大类相同，例如 80°→105°）出口沿环“扫”过去，其他路口交叉淡变；
出口 / 汇入 / 变道换边时路线变形；箭头或路线变到达时箭尾收进箭头头部、定位针落下；其他换族（转弯↔环岛、环岛→出环岛、
出口→汇入、到达换边、离开到达点）旧图形淡出并略微缩小，新图形同时按自己的出现动画画出；只有路口信息变化时只交叉淡变那些短路段。
判断“换了”用（族、方向大类、环岛出口角度 / 左右侧 / 通行方向），出口角度 3° 以内的抖动不算。流光、进度环、呼吸照常，
到达时没有流光。环岛的环心固定在徽章中心、每条辐条长度相同，换出口时环不移动。`[hero] arrow` 对环岛表示：环加辐条
外接圆的直径约为箭头外框的 1.15 倍。
