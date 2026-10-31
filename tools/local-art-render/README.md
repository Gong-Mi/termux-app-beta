# local-art-render — 无头 Canvas(Bitmap) 渲染差分实验室

在真实 ART/framework 上（`/system/bin/app_process64` + 真实 `TerminalRenderer`）测量
终端的 CPU 栅格化成本，比较两条渲染腿：

- **A**：`render(frame, canvas)` 全量重绘。
- **B**：`render(frame, canvas, skipCleanRows=true, previousFrame)` 干净行跳过。

只写软件 Bitmap/Canvas；不涉及 GPU、RenderThread、真机 UI 帧调度、输入延迟。不 root、
不装 APK、不改生产源码、不碰正在运行的 com.termux。

## 运行

```sh
python3 tools/local-art-render/run.py            # 构建 + 等价门 + 负控 + ABBA + 帧配对
python3 tools/local-art-render/run.py --mode build
python3 tools/local-art-render/run.py --mode equiv --frames 48
python3 tools/local-art-render/run.py --mode measure --frames 48 --rounds 4
python3 tools/local-art-render/run.py --mode paired --frames 48 --passes 3
python3 tools/local-art-render/run.py --mode stages --passes 5   # render() 阶段分解
python3 tools/local-art-render/run.py --mode paint              # 候选腿 C：等价门 + 两个负控
python3 tools/local-art-render/run.py --mode paintcpu           # 候选腿 C：ABBA + 帧配对 CPU
python3 tools/local-art-render/run.py --mode paintall           # 上面两者
```

默认证据目录 `tools/local-art-render/evidence/run-<UTC>/`，构建目录
`~/.hermes/cache/scratch/termux-art-render/build-<UTC>/`。两者都必须是全新或空目录，
脚本不会清理/覆盖已有内容。每次 ART 调用的完整 argv、rc、stdout、stderr、耗时都落在
`<out>/logs/`，机读汇总在 `<out>/summary.json`。

依赖：`javac`（JDK 21 亦可，`--release 8`）、Android SDK `android-36/android.jar`、
`build-tools/35.0.0/lib/d8.jar`、`clang`、`androidx.annotation` jar（Gradle 缓存）。
设备需有 `/system/fonts/Roboto-Regular.ttf`（Termux/Android 自带）。

## 固定输入

- 源码：`git show` 从固定提交取 terminal-emulator 全部源码 + terminal-view 的
  `TerminalRenderer` / `TerminalRenderFrame` / `TerminalRowSkipPolicy` /
  `TerminalRenderStepMetrics`；热工作树不作为源码读取。
- 负载：80×24、字号 24、固定 seed。每个 cell 依次发
  `ESC[38;2;r;g;bm`、`ESC[48;2;r;g;bm`、一个可见 ASCII 字符（正是生产 parser 快路径
  处理的真彩色形式）。
  - `full`：每帧重写全部 24 行 → 所有行每帧都脏，B 腿跳过 0 行。
  - `mixed`：首帧全屏，之后仅重写第 4..19 行 → 8 行可证明未变，B 腿可跳过。
- 帧构造：`synchronized (emulator)` 内 append + 构造 `TerminalModelFrame`
  （携带 dirty bits 与 previousScreen，复现 `TerminalParserWorker.publishFrame` 的行复用语义），
  再包成 `TerminalRenderFrame`；所有腿复用同一组预先构造的帧对象，保证输入逐字节相同。

## 门

1. **逐像素等价门**：同一进程内把 A、B 分别渲染到两张同尺寸保留型 Bitmap，逐帧
   `getPixels` 后 `Arrays.equals` 全图比较。任何一帧任何一像素不同即 rc=3。
2. **负控**：在隔离副本里把 `TerminalRowSkipPolicy.maySkipRow` 改成“无条件跳过中间行”，
   用独立 DEX 跑同一等价门；必须报告 MISMATCH，否则脚本失败。生产源码不动。
3. **测量门**：ABBA 每轮 A,B,B,A，默认 4 轮；每块记录进程 CPU
   （JNI `clock_gettime(CLOCK_PROCESS_CPUTIME_ID)`）、墙钟、跳过的行、访问的 cell、
   draw 调用计数与最终整图像素指纹。所有块最终指纹必须一致；full 的 B 腿必须 0 跳过，
   mixed 的 B 腿必须 >0。
4. **帧配对校验**（`--mode paired`）：每帧把 A、B 背靠背渲染到各自保留型 Bitmap
   （偶数帧 A 先、奇数帧 B 先），分别用进程 CPU 时钟计时，多个 pass 累加。两腿共享同一
   时刻的 CPU 频率/热状态，用来交叉校验 ABBA 块在共享手机上的漂移；同时逐 pass 做最终
   全图像素比较。

## 阶段分解（`--mode stages`）

用**隔离插桩副本**回答「render() 的时间花在哪个阶段」，生产源码与冻结基线都不动：

- `instrument.py` 以 15 个锚点向 `TerminalRenderer` 副本注入 `System.nanoTime` 计时和计数；
  任一锚点不唯一即硬失败。插桩源码落在证据目录 `logs/instr_TerminalRenderer.java`，
  并单独编译成 instr DEX（`build/instr-frozen`、`instr-classes`、`instr-dex`）。
- **行为不变门**：同一进程里基线渲染器与插桩渲染器渲染同一批预构造帧到两张同尺寸保留
  Bitmap，逐帧 `getPixels` + `Arrays.equals`。任何一帧不同即 rc=3——插桩只允许加计时。
- 相位桶互斥且相加等于整次调用：`policy`（跳过判定）、`row_setup`（光标/选择列 + 取行）、
  `row_body`（= `scan_runs` + `draw_call`）；`draw_call` 再拆 `paint_setup` / `paint_flags` /
  `rect_bg` / `rect_cursor` / `glyph` / `other`。光标/选择区投影单独报（子集，不重复计）。
- 每条腿三组前提：`full@roboto`（实验室基线字体）、`full@mono`（DroidSansMono，等宽）、
  `full-rowstyle@mono`（同样 1920 格/字形，但每行一个样式 → 25 次绘制/帧，run 数控制）。
- 噪声：阶段是墙钟 `nanoTime` 增量，共享机上被抢占的 pass 会整体偏大。`summary.json`
  按 pass 汇总并给出**中位 pass** 与每个阶段份额的 min/median/max；引用中位 pass。
- 覆盖门：中位 pass 的 `(policy+row_setup+row_body) / 进程 CPU` 必须落在 `[0.90, 1.10]`。

## 候选改动评测腿（`--mode paint` / `paintcpu` / `paintall`）

把候选改动施加在**隔离副本**上评测，与基线做逐像素 + CPU 差分；首个被测改动是
`drawTextRun` 里 5 个无条件 Paint setter 的差分化（见 RESULT.md §9）。

- **双实现**：`run.py` 复制冻结树到 `build/paint-frozen/`，新增 `TerminalRendererCand`
  （候选）与 `TerminalRendererCandBroken`（guard 改坏的负控）。类名改掉、**包名仍是
  `com.termux.view`**，因此与基线 `TerminalRenderer` 同 dex、同进程、静态类型，无 ClassLoader
  花招（双 `CLASSPATH` 条目在本机 `app_process64` 上会静默 SIGABRT）。
- **门**：`--mode equiv` 每帧 A/C 各画一张保留型 Bitmap，`getPixels` + `Arrays.equals` 全图比较；
  `--mutation broken-bold-guard` 走负控变体，必须报 MISMATCH（在 `full-attrs` 上 48/48 帧检出；
  在 `full` 上按设计是空操作，`run.py` 把它断言成 `NO_MISMATCH`）。
- **计数**：候选渲染器用 `labPaintReset()` / `labPaintReport()` 报告每个 setter 的
  attempts/issued，差值 = 真实省掉的调用（`attempts` 由结构门校验等于
  `5×draw_text_runs + draw_rects`）。
- **负载 `full-attrs`**：与 `full` 相同的 1,920 格/帧真彩，外加每格 SGR 属性
  （bold/dim/italic/underline/inverse/strike + 1/64 INVISIBLE）。只跑 `full`/`mixed` 时
  布尔 setter 恒为 false，任何属性缓存改动的等价门都**没有判别力**。

`full-rowstyle` / `full-uniform` 只用于 stages 模式：`full-rowstyle` 每行一个样式、随机字形；
`full-uniform` 每行一个样式且字形固定 `X`（在比例字体上也不触发 `fontWidthMismatch` 断 run）。

## 输出字段

`BLOCK` 行（每腿每轮一条原始记录）：

- `render_cpu_nanos`：只包住 render 调用的进程 CPU 累加（JNI 时钟）。
- `block_cpu_nanos`：整个块（含循环与时钟调用开销）的进程 CPU。
- `wall_nanos`：块墙钟。
- `skipped_rows` / `visited_rows` / `visited_cells`：`TerminalRenderStepMetrics` 真实计数。
- `final_pixel_hash`：整图 128 位非加密指纹（等价门本身是逐像素精确比较，不靠它）。

`summary.json` 汇总每轮 A/B 的均值与比值。只有默认 4 轮的小样本，不给置信区间，
不外推线上 App 的帧率。

## 已知边界

- 软件 Canvas 的 CPU 成本结构不等于硬件层/GPU 管线；跳过的行在真实分层画布上是否真能
  保留像素由调用方负责（本实验室用同一张保留型 Bitmap 模拟该前提）。
- **字体前提**：默认负载字体 `Roboto-Regular.ttf` 是比例字体，`mFontWidth` 取 `measureText("X")=15`，
  负载字符集里只有 8/47 个字符的 advance 与该值一致 → 96.9% 的 cell 触发 `fontWidthMismatch`，
  每格走一次 `canvas.save(); scale(...)`。`--mode stages` 的 `full@mono` 腿用
  `DroidSansMono.ttf`（47/47 一致、0 次重缩放）对照，同帧每帧快约 9%。
- 阶段计时用 `System.nanoTime`：进程被抢占时整段暂停会记到当时正在跑的阶段上；共享机上必须
  看中位 pass 与份额区间，不要引用单 pass 绝对值。
- 未覆盖：JIT 关闭、列数变化/resize、alternate screen、选择区域负载、反相视频、GPU 后端、
  代理对/补充平面字符（缓存不覆盖，仍每帧 `measureText`）。
- `full` 负载下 B 腿没有可跳过的行——这是结构事实，不是测量误差。
