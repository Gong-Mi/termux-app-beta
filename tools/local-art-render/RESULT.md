# local-art-render：无头 Canvas 渲染差分实验室 — 结果

状态：**PASS**（等价门、负控、测量门全部通过）。证据目录：
`tools/local-art-render/evidence/final-run3/`（完整一轮）+ `replicate-1/`、`replicate-2/`（独立重复测量）。
测量日期 2026-10-31（CST）。

## 0. 边界

- 运行时：`/system/bin/app_process64`，真实 ART + framework native 已注册；ambient 环境仅去掉
  `LD_PRELOAD`/`LD_LIBRARY_PATH`，覆盖 `CLASSPATH` 指向本实验室 DEX。
- 测量对象：真实 `TerminalRenderer` 在软件 `Bitmap`/`Canvas` 上的 CPU 栅格化。
- **不是**：GPU、RenderThread、真机 UI 帧调度、输入到呈现延迟、线上 App 的绝对帧率。
- 不改生产源码（全部源码用 `git show` 冻结）、不 root、不装 APK、不碰正在运行的 com.termux。

## 1. 身份与构建

| 项 | 值 |
|---|---|
| 源码基线 | `0b5e92864888b5c960b013d6a72bf48b7353d157`（工作树 HEAD 为 `551fb3b3`，但 `git diff 0b5e928 HEAD -- terminal-emulator terminal-view` 为空，终端源码一致） |
| 冻结源文件 | 30 个（terminal-emulator 26 + terminal-view 4），共 395,298 B；`summary.json.sources` 有逐文件 SHA-256 |
| 参与编译的 view 类 | `TerminalRenderer`、`TerminalRenderFrame`、`TerminalRowSkipPolicy`、`TerminalRenderStepMetrics` |
| 编译 | `javac --release 8`，rc=0，32 个源文件（30 冻结 + 2 驱动） |
| DEX | 139,712 B，SHA-256 `b4ca7d4595cba6f0515dbdc493d9e8933910585c34a28e9d9f1e2b2a9903a1e2` |
| JNI 时钟 | `libartcpuclock.so`，SHA-256 `1991a9d7fbe36e91e75e245e6c6c95ee1d52e55188ebcf1d9aa53c58deff4ee0` |
| 运行时 | `Dalvik 2.1.0`（ART），Android 16 / SDK 36，arm64-v8a，8 核，max heap 512 MiB |
| 设备 | `Redmi/rothko/rothko:16/BP2A.250605.031.A3/OS3.0.307.0.WNNCNXM:user/release-keys` |
| CPU 时钟源 | `jni:clock_gettime(CLOCK_PROCESS_CPUTIME_ID)`（进程全部线程；无降级） |

构建命令 rc：javac 0、D8 0、clang 0。final-run3 的 8 次 ART 调用 rc 全 0：

| 调用 | rc | 秒 |
|---|---|---|
| equiv_full | 0 | 2.51 |
| equiv_mixed | 0 | 2.37 |
| negctl_full | 0 | 3.14 |
| negctl_mixed | 0 | 2.50 |
| measure_full | 0 | 23.97 |
| measure_mixed | 0 | 17.19 |
| paired_full | 0 | 5.37 |
| paired_mixed | 0 | 4.73 |

## 2. 负载

- 80×24，字号 24，Roboto-Regular（`/system/fonts/Roboto-Regular.ttf`）；font width 15.000000，
  line spacing 29；Bitmap **1200×704**（ARGB_8888）。
- 每格依次发 `ESC[38;2;r;g;bm`、`ESC[48;2;r;g;bm`、一个可见 ASCII 字符；颜色由固定 seed 的
  splitmix 生成；每帧 1920 格。
- `full`：每帧重写全部 24 行。48 帧，**3,362,762 B**，SHA-256
  `61f1d347615ae52158fe6dcc8e7bb1d0ff095af3d7e6a38d3414a31c00bc633b`。
- `mixed`：首帧全屏，之后只重写第 4..19 行（16 行），第 0–3、20–23 行保持不变。48 帧，
  **2,265,278 B**，SHA-256
  `db888d772a4e32be41169643d64f680e36384d744ac6e1213ab78987411abcfc`。
- 帧在 `synchronized (emulator)` 内 append 后用 `TerminalModelFrame`（带 dirty bits 与
  previousScreen）采集，复现 `TerminalParserWorker.publishFrame` 的行复用语义；两腿复用同一组
  预构造帧对象。两个独立进程打印的字节流 SHA-256 完全一致（见各 log 的 `WORKLOAD` 行）。

## 3. 等价门（逐像素）

方法：同一进程内 A（`render(frame, canvas)` 全量）与 B（`render(frame, canvas, true,
previousFrame)` clean-row-skip）逐帧渲染到两张同尺寸保留型 Bitmap，`getPixels` 后
`Arrays.equals` 做全图精确比较（1200×704 = 844,800 像素/帧，48 帧 = 40,550,400 次像素比较/负载）。
这里不用 hash 代替比较；下文 hash 只是最终指纹。

| 负载 | 帧 | 不一致帧 | 不一致像素 | B 跳过行 | B 访问 cell | drawRect / drawTextRun | 最终像素指纹 |
|---|---|---|---|---|---|---|---|
| full | 48 | 0 | 0 | 0 | 92,160 | 92,208 / 92,160 | `f36106fa42f92f48d93fb7039525d417` |
| mixed | 48 | 0 | 0 | 375 | 62,160 | 62,208 / 62,160 | `920dff43a5fa14af293df7cfc94a4fcc` |

- full 的 92,208 = 92,160 个 cell 背景矩形 + 48 个光标块；两腿 draw 计数完全相同。
- mixed 的 375 跳过行 = 首帧后 7 + 46×8，正好 8 行静态区（含第 1 帧前一帧光标行）→ 少访问
  30,000 个 cell、少 30,000 次 drawRect/drawTextRun。
- 两个负载的等价门均通过；最终指纹与测量/配对模式完全一致，说明帧序列跨进程确定。

## 4. 负控（隔离副本，生产源码未动）

把 `TerminalRowSkipPolicy.maySkipRow` 的隔离副本改成「`retainedCanvas && previous != null` 时
无条件跳过中间行」，独立编译成 mutant DEX，跑同一等价门：

| 负载 | 结果 | 不一致帧 | 首帧 | 首像素下标 | 每帧不一致像素 | 总不一致像素 | B 跳过行 |
|---|---|---|---|---|---|---|---|
| full | MISMATCH | 47 / 48 | 1 | 426,000 | 34,800 | 1,635,600 | 47 |
| mixed | MISMATCH | 47 / 48 | 1 | 426,000 | 34,800 | 1,635,600 | 422 |

- 426,000 不是随意数：1200 宽 × 355 = 426,000，正好落在第 12 行（29 px 行高）带内。
- 34,800 = 1200 × 29 = 正好一整行像素；1,635,600 = 47 × 34,800。门以精确像素比较检出单行漏画，
  说明它有判别力，不是「hash 差不多」。
- mutant 运行 rc=0 的语义是「按预期检出了 MISMATCH」；脚本对正常腿与变异腿使用相反的期望。

## 5. CPU 差分

### 5.1 ABBA 块（主协议，4 轮/负载，A,B,B,A）

final-run3 每轮 A/B 各 2 块，48 帧/块；下表为每轮两块均值（原始 16 块/负载在
`evidence/final-run3/summary.json` 与 `logs/05_measure_full.log`、`06_measure_mixed.log`）：

| 负载 | 轮 | A render CPU (ms) | B render CPU (ms) | B/A | B 跳过行 |
|---|---|---|---|---|---|
| full | 1 | 960.03 | 940.53 | 0.9797 | 0 |
| full | 2 | 877.50 | 885.33 | 1.0089 | 0 |
| full | 3 | 887.94 | 895.04 | 1.0080 | 0 |
| full | 4 | 854.33 | 859.49 | 1.0060 | 0 |
| mixed | 1 | 830.93 | 557.24 | 0.6706 | 375 |
| mixed | 2 | 851.99 | 577.46 | 0.6778 | 375 |
| mixed | 3 | 836.73 | 565.14 | 0.6754 | 375 |
| mixed | 4 | 839.16 | 585.92 | 0.6982 | 375 |

块中位数（48 帧）：

- full：A 877.50 ms（18.28 ms/帧），B 895.04 ms（18.65 ms/帧）；B/A 轮中位数 1.0070。
- mixed：A 836.88 ms（17.44 ms/帧），B 568.53 ms（11.84 ms/帧）；B/A 轮中位数 0.6766。

三次独立执行（同一 DEX `b4ca7d45…`）的轮中位数：

| 运行 | full B/A | mixed B/A |
|---|---|---|
| final-run3 | 1.0070 | 0.6766 |
| replicate-1 | 0.9938 | 0.6835 |
| replicate-2 | 0.9859 | 0.6785 |

即 full 在 0.986–1.007 之间、围绕 1.0；mixed 稳定在 0.677–0.684。绝对 CPU 时间随设备状态漂移
（full A 中位数三次为 877 / 864 / 968 ms），比值才是可比的量。

### 5.2 帧配对交叉校验（抗频率/热漂移）

每帧把 A、B 背靠背渲染到各自保留型 Bitmap（偶数帧 A 先、奇数帧 B 先），用进程 CPU 时钟分别包住
单次 render，3 个 pass 累加。这样两腿共享同一时刻的 CPU 频率/热状态。

| 负载 | A CPU (3 pass) | B CPU (3 pass) | B/A | 每 pass 累计比值 | 跳过行 | 像素一致 |
|---|---|---|---|---|---|---|
| full | 2,503.29 ms | 2,505.61 ms | **1.000929** | 0.9913 / 0.9980 / 1.0009 | 0 | 1 |
| mixed | 2,611.42 ms | 1,745.41 ms | **0.668376** | 0.6624 / 0.6671 / 0.6684 | 1,125 (=375×3) | 1 |

配对模式把 full 压到 1.0009、mixed 压到 0.6684，且 mixed 三个 pass 漂移 <1%。ABBA 的块间波动
主要来自 CPU 频率/热与系统干扰，不是两腿差异。

### 5.3 解释

- **full：clean-row-skip 结构上不可用**。每帧 24 行全脏，B 跳过 0 行，访问 cell、drawRect、
  drawTextRun 计数与 A 逐项相等，CPU 比 1.00。这不是「优化无效」的测量误差，而是判据没有可跳过对象。
- **mixed：收益与未变行占比成正比**。跳过 8/24 行 → 少访问 32.55% 的 cell，CPU 降到 0.668
  （≈2/3；略低于 0.6745 的 cell 占比，因为被跳过的静态行每帧内容相同、单格成本略低）。
- 对用户实测的 `pixel-loop --fit fill` 全屏真彩刷屏：**若**其每帧确实重写所有行（本实验 full
  负载的模型），行级跳过没有可跳过对象，不会降低 RenderThread/主线程的绘制成本。可动的杠杆不在
  行级跳过，而在减少每格 draw 调用/文本 shaping，或走批量位图/纹理路径——这些替代方案本实验未测。
- 行跳过只在「有稳定不变的整行」时有意义（如固定页眉/页脚 + 局部动画区）。

## 6. 复现

```sh
cd /data/data/com.termux/files/home/fix/termux-beta-local-art
python3 tools/local-art-render/run.py \
  --out tools/local-art-render/evidence/final-run3 \
  --build-dir ~/.hermes/cache/scratch/termux-art-render/build-final-run3
```

默认参数：`--frames 48 --rounds 4 --passes 3`，源码提交 `0b5e928…`。输出目录必须全新/空；
脚本不覆盖旧证据。机读汇总：`evidence/final-run3/summary.json`；每次 ART 调用的完整 argv/rc/
stdout/stderr：`evidence/final-run3/logs/`。

## 7. 未覆盖 / 风险

- 软件 Canvas 的 CPU 成本结构 ≠ 硬件层/GPU 管线；跳过的行在真实分层画布上能否保留像素由调用方
  负责（本实验室用同一张保留型 Bitmap 模拟该前提）。
- 未覆盖：JIT 关闭、resize/列数变化、alternate screen、文本选择、反相视频、GPU 后端、
  真实 PTY 与输入调度。
- 手机是共享设备：绝对 CPU 时间跨运行漂移可达 ~10%，ABBA 单块偶发 ~20% 干扰；结论只用同轮
  比值与帧配对比值，不外推线上帧率。
- 负控只证明「漏跳一行会被逐像素门抓到」，不等价于证明所有 skip 判据分支都被覆盖。

---

## 8. （追加轮）render() 阶段分解：`full` 负载的瓶颈在「每格一次 canvas.drawTextRun」

本节按用户中途调整的优先级执行：**特殊内容负载（CJK/组合符/emoji/混宽/末列/光标/选择区/帧间宽度变化）延后**，
本轮只做阶段分解，回答「瓶颈在哪个阶段」。§0–§7 的既有内容与结论未改动。

### 8.1 先答：现有 `TerminalRenderStepMetrics` 够不够

不够，但能当交叉校验。它已有 3 个计时桶 + 6 个计数：

| 已有字段 | 覆盖面 | 缺什么 |
|---|---|---|
| `paint_setup_nanos` | `drawTextRun` 内 palette/effect 解码、反相、save/scale | 不含 `setFakeBold/Underline/Skew/Strike/Color`（它在 t2 之后）|
| `draw_rect_nanos` | 背景 `drawRect` **和**光标 `drawRect` 合并 | 无法分离背景与光标 |
| `draw_text_nanos` | t2 之后的 flags + `canvas.drawTextRun` + restore | 无法分离字形调用与 Paint 设值 |
| `visited_cells` / `glyph_measure_calls` / `draw_*_calls` / `skipped_rows` | 计数准确 | 无 advance 缓存命中分类、无投影归属 |

用上一轮 `final-run3` 的 full 块验证：`paint 7.4 + rect 78.6 + text 930.5 = 1016.6 ms` 对
`render_cpu 1016.2 ms`，即三桶已经吃掉 100%，**但行扫描/run 构建/查表全被塞进这 100% 的噪声里**，
无法判断它到底占多少。所以本轮：三桶用于交叉校验，细项用隔离插桩副本直接测。

### 8.2 基线是否已有 measure 缓存（查证）

有，且在渲染热路径上彻底生效：

| 项 | 结论 |
|---|---|
| `asciiMeasures[127]` | 构造期一次性 `measureText` 填满，ASCII 走数组 |
| `bmpMeasures[0x10000]` | 懒加载 BMP advance 缓存，`0f` 表示未填 |
| `measureCodePoint()` | 仅非 ASCII 才调用；补充平面（代理对）每帧重测（不进表） |
| 提交 8c363af9 | `perf(terminal-view): cache BMP code-point advances in renderer`（2026-08-21）**不是**基线 `0b5e928` 的祖先（在 `origin/refactor/parser-worker-mailbox` 上），但同一改动经 `b71ca564`（parser worker 合并）进入基线；基线的该代码块与 8c363af9 版本逐字一致（`diff` 只见后续可观测性新增） |
| 实测（本轮 full，460,800 cell） | `measure_ascii=460,800`、`measure_bmp_hits=0`、`measure_bmp_misses=0`、`measure_supp=0` → **渲染期 `Paint.measureText` 调用 0 次** |

即：ASCII 负载下 measure 完全不是瓶颈；非 ASCII BMP 首帧后是缓存命中；只有代理对每帧重测（本轮未覆盖）。

### 8.3 方法：隔离插桩副本 + 行为不变门

- 新增 `tools/local-art-render/instrument.py`：15 个锚点向 `TerminalRenderer` 副本注入 `System.nanoTime`
  计时与计数，任一锚点不唯一即硬失败（不允许「插了一半」）。只写 build 目录里的副本，
  生产源码与冻结基线不动；插桩后的完整源码落在 `logs/instr_TerminalRenderer.java`（SHA-256
  `a478fe2d…`，DEX `e052c70c…`，150,156 B）。
- **行为不变门**：同一进程、同一批预构造帧，基线 `TerminalRenderer` 与插桩版各画一张同尺寸保留
  Bitmap，逐帧 `Arrays.equals` 全图比较 → 两轮各 240/240 帧 `pixel_mismatch_frames=0`。
  插桩只加计时，不改一个绘制语句；这条门证明它。
- 计时：整次 `render` 用 `CLOCK_PROCESS_CPUTIME_ID` 包裹（`cpu_ref` = 基线渲染器，`cpu_inst` = 插桩版），
  阶段用 `nanoTime`。相位桶互斥且相加等于整次调用：`policy + row_setup + row_body`，
  `row_body` 再拆 `scan(=row_body−draw_call) + draw_call`。
- 噪声处理：手机是共享设备（本轮 load average 19–20），单个 pass 被抢占时整段墙钟会记到当时正在跑的
  阶段上。所以按 pass 汇总后取**进程 CPU 中位的那个 pass**，并报 min/max 份额；覆盖率
  `相位总和 / 进程 CPU` = 1.010–1.037（原始桶含标定 ~100–130 ns/对的计时开销，正好就是这 1–4%）。
- 负控照旧：隔离 mutant 副本（`maySkipRow` 无条件跳中间行）在 full/mixed 各 47/48 帧 MISMATCH，
  first_frame=1；证明逐像素门仍有判别力。

### 8.4 三腿阶段分解（`--mode stages`，48 帧/pass × 5 pass，中位 pass）

三腿跑的是**同一批帧字节**，只换渲染侧前提：

- `full@roboto`：实验室既定基线字体（比例字体，见 §8.7）
- `full@mono`：真等宽终端字体 `DroidSansMono`（同一批帧、同样每格换样式，但不触发缩放）
- `full-rowstyle@mono`：同样 1920 格/帧、同样 1920 个字形，但每行一个样式 → **25 次绘制/帧**而非 1920 次
  （run 数控制：只改调用次数，不改字形数量）

`stages-final-2`（较安静的一轮）每帧 CPU 与份额：

| 阶段 | full@roboto | full@mono | full-rowstyle@mono | 每次开销 |
|---|---|---|---|---|
| 每帧进程 CPU | **20.11 ms** | **18.46 ms** | **2.81 ms** | 1920 / 1920 / 1920 格 |
| policy（跳过判定+记账） | 0.03% | 0.04% | 0.03% | 244 / 290 / 38 ns/行 |
| row_setup（光标/选择列+取行取文本） | 0.03% | 0.03% | 0.12% | 259 / 228 / 145 ns/行 |
| **scan_runs（行扫描/wcwidth/样式/run 构建/advance 查表）** | **1.19%** | **1.28%** | **6.01%** | 125 / 123 / 88 ns/cell |
| **draw_call（所有 drawTextRun 方法总时长）** | **100.0%** | **101.2%** | **94.8%** | 10.47 / 9.73 / 106.8 µs/次 |
| ├ paint_setup（palette/effect/scale） | 0.69% | 0.39% | 0.03% | 73 / 38 / 36 ns |
| ├ paint_flags（5 个 Paint setter） | 0.47% | 0.54% | 0.13% | 49 / 52 / 143 ns |
| ├ **draw_rect_bg（背景矩形）** | **7.29%** | **7.57%** | **3.42%** | 764 / 728 / 3,849 ns |
| ├ draw_rect_cursor（光标块） | 0.000% | 0.000% | 0.03% | 1 次/帧 |
| ├ **draw_glyph（canvas.drawTextRun 本身）** | **88.65%** | **89.89%** | **90.98%** | **9.29 / 8.64 / 102.4 µs/次** |
| └ draw_other（restore/簿记/调用开销） | 2.89% | 2.76% | 0.25% | 303 / 265 / 281 ns |
| projection_runs（光标/选择区覆盖的 run，子集不重复计） | 0.05% | 0.04% | 0.80% | 1 次/帧 |

（`draw_call` 份额 >100% 是因为原始桶含计时开销；覆盖率见 §8.3。子项是 `draw_call` 的分解，不另加总。）

复现轮 `stages-final-1`（同一 DEX，设备更忙）：

| 阶段 | full@roboto | full@mono | full-rowstyle@mono |
|---|---|---|---|
| 每帧进程 CPU | 28.63 ms | 24.51 ms | 3.31 ms |
| scan_runs | 1.15% | 1.33% | 6.05% |
| draw_glyph | 89.30% | 90.89% | 92.08% |
| draw_rect_bg | 7.17% | 7.70% | 4.26% |
| draw_call 每次 | 14.96 µs | 13.05 µs | 128.4 µs |

两轮的**份额**一致到 1–2 个百分点（绝对值随设备负载漂 30%，比值稳定）。

### 8.5 计数（每帧，`full`，两轮相同）

| 计数 | 值 | 说明 |
|---|---|---|
| visited cells | 1,920 | 80×24 |
| drawTextRun 调用 | 1,920 | 每格样式都不同 → 每格一个 run，每 run 1 个字形 |
| 背景 drawRect | 1,920 | 每格都有非默认底色 |
| 光标 drawRect | 1 | 光标在最后一格 |
| 字形数 | 1,920 | 与 cell 数相等 |
| `measure_ascii` / bmp / supp | 1,920 / 0 / 0 | 全部命中 127 项 ASCII 表 |
| `splits_style` | 1,920 | 每个 cell 都因样式变化断 run |
| `splits_cursor` | 1 | 光标进出 |
| `splits_font_width` | **446,725 / 460,800 = 96.9%（roboto）**；**0（mono）** | 比例字体把几乎每格推进 canvas.scale 路径 |
| rowstyle 腿的调用数 | 25/帧 | 24 行 + 光标断一次 |

### 8.6 固定开销 vs 每字形：两点拟合

用同字形数、不同 run 长度的两条腿做线性拟合 `t(n) = a + b·n`（n = 每次调用的字形数）：

| 轮 | t(1) | t(80) | 每次调用固定 a | 每字形 b | 固定占比 |
|---|---|---|---|---|---|
| 复现 1 | 11.60 µs | 122.06 µs | **10.20 µs** | 1.40 µs | 87.9% |
| 复现 2 | 8.64 µs | 102.41 µs | **7.46 µs** | 1.19 µs | 86.3% |

即：**一个 1 字形的 `canvas.drawTextRun` 里，86–88% 是「发起这次调用」的固定成本，只有 1.2–1.4 µs
是字形本身**。把 1920 次调用合并成 25 次（字形数完全不变）：

| 轮 | full@mono 每帧 | rowstyle 每帧 | 倍数 |
|---|---|---|---|
| 复现 1 | 24.51 ms | 3.31 ms | **7.40×** |
| 复现 2 | 18.46 ms | 2.81 ms | **6.56×** |

（rowstyle 腿同时把背景矩形从 1920 次降到 25 次，所以这 6.6–7.4× 是「调用次数」整包收益，
其中字形阶段自身 855.8→122.9 ms = 6.96×。）

### 8.7 本轮发现的实验前提：基线字体是比例字体

- `Roboto-Regular.ttf`：`mFontWidth = measureText("X") = 15`；负载字符集 47 个字符中只有 **8 个**
  的 advance 与该值相差 ≤1% → **96.9% 的 cell 触发 `fontWidthMismatch`**，每格都走
  `canvas.save(); scale(...)` 重缩放路径。
- `DroidSansMono.ttf`：47/47 一致，`splits_font_width=0`；同一批帧每帧快 **8.9%**（20.11 → 18.46 ms），
  单次调用 10.47 → 9.73 µs（**+7.7%** 是缩放路径的代价）。
- 影响：上一轮 §5 的**绝对** CPU 数字带约 7–9% 的缩放路径开销；**比值结论（B/A = 0.67 / 1.00）不受影响**，
  因为两腿同字体同路径。「每格一次绘制调用」的结构在两种字体下都成立。
- 这是本轮新增的边界，之前未记录：实验室默认字体不是终端常用的等宽字体。

### 8.8 结论（明确回答「瓶颈在哪个阶段」）

`full`（全屏真彩、每帧全重写、1920 格）下：

1. **88.7–89.9% 的 render CPU 花在 `canvas.drawTextRun`**，每帧 1,920 次调用、每次 1 个字形。
2. 其中 **86–88% 是「每次调用」的固定开销（7.5–10.2 µs）**，真正的字形光栅化只有 1.2–1.4 µs/字形。
3. **7.3–7.6% 是背景 `drawRect`**（每帧 1,920 次，0.73–0.76 µs/次）。
4. **模型侧（行扫描 + wcwidth + 样式解码 + run 构建 + advance 查表）只有 1.2–1.3%**（125 ns/cell）。
   策略判定、取行、光标/选择区投影合计 ≤0.1%。
5. 所以瓶颈**不在**解析/扫描/测量（measure 缓存已生效，渲染期 0 次 `measureText`），也**不在**字形本身，
   而在**每格发起一次 Canvas 文本调用的固定成本**。可动的杠杆按量级排序：
   减少 `drawTextRun` 调用数（合并同样式 run，本轮实测 6.6–7.4×）> 降低单次调用成本
   （字形图集/位图缓存，未测）> 减少背景矩形调用数（约 7%）> 行级跳过（只在有稳定整行时按比例省，
   且**不改变剩余每格的单位成本**）。
6. 与 §5 的关系：跳过 8/24 行省 33% 的 cell → B/A = 0.67；剩下的 2/3 里仍有 88% 是 drawTextRun
   调用开销。**「行级跳过」和「减少每格调用」是不同层的杠杆，可以叠加，不能互相替代。**

### 8.9 边界（本轮新增）

- 软件 Bitmap/Canvas（Skia CPU 光栅），不是 GPU/RenderThread；GPU 后端每次调用的固定成本可能不同。
- 设备为共享机，跑测时 load average 19–20；绝对值跨轮漂 30%（20.11 vs 28.63 ms/帧），只用同轮份额、
  中位 pass 与同进程 interleaved 的 `probe_ratio`（插桩版/基线 = 1.000–1.040，两轮证据）。
- 阶段计时是墙钟 `nanoTime` 增量：进程被抢占时整段暂停会记到当时正在跑的阶段上（中位 pass + min/max
  份额已缓解，未消除）。
- `full` 是「每格都不同真彩样式」的最坏情况；真实屏幕上同样式连续出现时 run 会更长，本实验的
  rowstyle 腿给出的是「同样式成组」的上界收益，不是线上预测。
- 代理对/补充平面字符仍每帧 `measureText`（缓存不覆盖），本轮负载不含，未测。

### 8.10 复现

```sh
cd /data/data/com.termux/files/home/fix/termux-beta-local-art
python3 tools/local-art-render/run.py --mode all --passes 5 \
  --out tools/local-art-render/evidence/stages-final-1-<UTC> \
  --build-dir ~/.hermes/cache/scratch/termux-art-render/build-final1-<UTC>
python3 tools/local-art-render/run.py --mode stages --passes 5 \
  --out tools/local-art-render/evidence/stages-final-2-<UTC> \
  --build-dir ~/.hermes/cache/scratch/termux-art-render/build-final2-<UTC>
```

证据：`evidence/stages-final-1-20261031T121548Z/`（全量门：equiv/负控/ABBA/帧配对/阶段）、
`evidence/stages-final-2-20261031T121854Z/`（阶段复现）。主 DEX `3cc03148…`（147,092 B），
插桩 DEX `e052c70c…`（150,156 B），插桩源码 `logs/instr_TerminalRenderer.java`（`a478fe2d…`）。
`summary.json.stages[*]` 有每 pass 明细、中位 pass、份额 min/median/max、全部计数与 `font_advances`。

**未完成（按用户指令延后）**：特殊内容负载 8 条（cjk-wide / combining / emoji / mixed-width-boundary /
wide-last-column / cursor-on-wide / selection-over-wide / width-change-frame），以及「不取舍」B′ 腿。
本轮没有留下半成品代码。
