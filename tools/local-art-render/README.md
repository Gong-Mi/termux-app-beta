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
- 未覆盖：JIT 关闭、列数变化/resize、alternate screen、选择区域、反相视频、GPU 后端。
- `full` 负载下 B 腿没有可跳过的行——这是结构事实，不是测量误差。
