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

## 9. （追加轮）候选改动评测腿：`drawTextRun` 的 Paint 状态差分

本轮加的不是「又一条腿」，而是**评测任何候选改动的样板**：把改动施加在冻结 `TerminalRenderer`
的隔离副本上，用**两个不同实现**（不是同一个类两次）做逐像素等价门，再用 ABBA + 帧配对量 CPU。
首个被测改动是 `drawTextRun` 里 5 个无条件 `Paint` setter 的差分化。§0–§8 未改动。

### 9.1 先答：等价成立，收益量不出来（不夸大）

| 问题 | 结论 |
|---|---|
| 逐像素等价？ | **成立**。48 帧 × `full` / `mixed` / `full-attrs`，两轮独立执行，`differing_frames=0`，且 A 腿指纹与 §3 基线逐位相同 |
| 省了多少次 setter 调用？ | `full`/`mixed`：**7,680 次/帧**（4 个布尔 setter 命中率 100.00%）；`full-attrs`：3,775 次/帧（命中率 49.94%）。`setColor` **一次也不省**（真彩下每格必变） |
| CPU 收益？ | **低于本实验室对该改动的分辨力**。上界 0.12%（见 §9.8），实测 6 个配对比值 0.9937–1.0049，两轮**方向相反**。不给正收益结论 |
| 那它的价值？ | 「可证等价 + 计数确定」的**样板**：以后任何 renderer 内部改动都能照这条腿走一遍。不是本轮性能主力（性能主力仍是 §8.8 的调用数合并） |

### 9.2 改动内容（隔离副本，生产源码未动）

`TerminalRenderer.java` 第 292/298/323–327 行共 7 个无条件 `mTextPaint.set*` 全部改走差分助手：

```java
 // 背景矩形（292）            原: mTextPaint.setColor(backColor);
                                         labSetColor(backColor);
 // 光标（298）                原: mTextPaint.setColor(cursor);
                                         labSetColor(cursor);
 // 文字块（323-327）          原: 5 个无条件 setter
             labSetBold(bold);
             labSetUnderline(underline);
             labSetSkewX(italic ? -0.35f : 0.f);
             labSetStrikeThru(strikeThrough);
             labSetColor(foreColor);
             mPaintStateValid = true;
```

新增 6 个字段（`mPaintStateValid` / `mPaintColor` / `mPaintBold` / `mPaintUnderline` /
`mPaintStrikeThru` / `mPaintSkewX`）+ 5 个助手。每个助手是

```java
        if (mPaintStateValid && mPaintX == x) return;
        mTextPaint.setXxx(x);  mPaintX = x;  labXxxIssued++;
```

三条不变量（这是「等价性由构造保证」的全部内容）：

1. 类内**所有** `mTextPaint` 变更只经这 5 个助手（`candidate.py` 的覆盖断言：除构造函数的
   `setTypeface/setAntiAlias/setTextSize` 外，任何游离的 `mTextPaint.set*` 直接硬失败）。
2. `mPaintStateValid` 初始 `false`，**只在文字块末尾**置 `true`：只画背景/光标矩形、或
   `INVISIBLE` 跳掉整个文字块的 run，都不会声称「文字 flags 已应用」；下一次可见 run 全部强制。
3. 状态只在**真正调用 setter 之后**更新（先 `setXxx` 后写字段），所以缓存永远等于 Paint 实际状态。

因此一次 `drawTextRun` 里 Paint 的**最后一次**写入序列不变（背景色 → 光标色 → 5 个文字属性），
交给 `canvas.drawTextRun` 的 Paint 状态与基线完全一致。仍然必须过像素门（§9.4），因为
「由构造保证」只是推理，不是证据。

差分源码落在 `evidence/paint-state-20261031T141955Z/logs/TerminalRendererCand.java`
（SHA-256 `ef5cf874c507c664…`），负控变体 `TerminalRendererCandBroken.java`（`a77a4773d011367e…`）。
相对冻结源码：+94 / −10 行。

### 9.3 方法：为什么是「同包改名」而不是第二个 ClassLoader

要求是「A 腿与 C 腿在同一进程、同一批帧、逐像素比较」，但**必须是两个不同实现**。踩过两条死路：

- 双条目 `CLASSPATH=dexA:dexB` → `app_process64` **静默 SIGABRT**（rc=134，stdout/stderr 全空）。
- `DexClassLoader` 子加载器（child-first）→ 同样静默 abort；且 `TerminalRenderFrame` 会被子加载器
  复制一份，`render()` 签名对不上（ClassCastException 风险）。

可行做法：`run.py` 把冻结源码整树复制到 `build/paint-frozen/`，在其中**新增**两个文件
`TerminalRendererCand.java` / `TerminalRendererCandBroken.java`——类名改掉、**包名保持
`com.termux.view`**（保留包私有访问），与基线 `TerminalRenderer` 一起编进**同一个 dex**。
于是：

- 单进程、单 dex、单 `CLASSPATH` 条目；
- A 腿 = `com.termux.view.TerminalRenderer`，C 腿 = `com.termux.view.TerminalRendererCand`，
  `PAINT_CLASSES same_class=0`（运行时打印证据，见 §9.4）；
- 静态类型、无反射、无调用开销不对称；
- 生产源码 / 冻结树 / 工作树都没有被写。

新增 `candidate.py`（改名 + 差分 + 覆盖断言 + guard 负控）与 `java/.../PaintLegs.java`
（`--mode equiv|abba|paired`，独立 main，只编进 paint dex；其它模式的主 dex 仍只含冻结树）。

### 9.4 逐像素等价门（`--mode paintall`，48 帧，两轮）

同一进程内 A、C 各画一张同尺寸（1200×704）保留型 Bitmap，每帧 `getPixels` + `Arrays.equals`
全图比较：

| 负载 | 帧 | 不一致帧 | 不一致像素 | A 腿最终指纹 | 与 §3 基线指纹 |
|---|---|---|---|---|---|
| `full` | 48 | 0 | 0 | `f36106fa42f92f48d93fb7039525d417` | **逐位相同** |
| `mixed` | 48 | 0 | 0 | `920dff43a5fa14af293df7cfc94a4fcc` | **逐位相同** |
| `full-attrs`（新增） | 48 | 0 | 0 | `4c57410fc08d9b5af88e335a67146326` | 新负载 |

两轮（`paint-state-…141955Z`、`paint-state-rep2-…142338Z`）三个指纹**完全相同** → 门是确定性的。
A 腿指纹与 §3 的基线指纹逐位相同，同时说明：把两个候选类加进 dex **没有扰动**基线 `TerminalRenderer`
的行为。

`full-attrs` 是本轮新增的**第 5 个负载**（`full`/`mixed` 字节未变：`full` 的
`WORKLOAD sha256=61f1d347…`、`bytes=3,362,762` 与 §8 那一轮完全一致）。它 = 与 `full` 相同的
1,920 格/帧真彩负载 + 每格 `ESC[0m` 后按 hash 位重放 bold/dim/italic/underline/inverse/strike，
另加 1/64 的 `INVISIBLE`。**没有它，本轮的门几乎没有判别力**——原因见 §9.5。

### 9.5 负控：旧 mutant 仍检出 + 新 guard 负控（含一个诚实的「检不出」）

| 负控 | 负载 | 结果 | 不一致帧 | 说明 |
|---|---|---|---|---|
| 旧：`maySkipRow` 无条件跳中间行 | `full` | **MISMATCH** | 47/48 | §4/§8 的控制仍然有效 |
| 旧：同上 | `mixed` | **MISMATCH** | 47/48 | 同上 |
| 新：候选 **bold guard 改坏**（bold 变化时不调 setter） | `full-attrs` | **MISMATCH** | **48/48**，`first_frame=0` | 门能抓「该调没调」 |
| 新：同上 | `full` | NO_MISMATCH | 0/48 | **预期如此，且被断言**，见下 |

`full` 上检不出不是门的缺陷，而是负载的前提：`full` 只有真彩、没有任何 SGR 属性，`bold` 恒为
`false`，所以「bold 变化时不调 setter」这个 bug 在该负载上是**空操作**（首帧强制写一次 `false`
之后本来就再也不需要写）。这条负控把「为什么需要 `full-attrs`」变成了实证：**一个只跑真彩的
等价门，无法验证任何 Paint 属性缓存改动**。`run.py` 因此把这条期望写成断言
（`paint_negctl_guard["full"].result == "NO_MISMATCH"`），而不是忽略它。

### 9.6 每帧省掉的 setter 调用（与 §8 的 `paint_flags` 对齐）

| 负载 | 布尔 setter 尝试/帧 | 实际调用/帧 | 命中率 | `setColor` 尝试/帧 | 实际调用/帧 | **省掉/帧** |
|---|---|---|---|---|---|---|
| `full` | 7,680（4×1,920） | 0.08（整个 48 帧只写 4 次） | **100.00%** | 3,841 | 3,841 | **7,679** |
| `mixed` | 7,680 | 0.08 | **100.00%** | 3,841 | 3,841 | **7,679** |
| `full-attrs` | 7,558 | 3,784 | **49.94%** | 3,810 | 3,810 | **3,775** |

- 「尝试数」= 基线会发出的调用数（助手在每条路径上），所以 **attempts − issued 就是真实省掉的调用**，
  不是基线本来就能省的。结构门：`attempts == 5×draw_text_runs + draw_rects`（`full`/`mixed` 精确相等；
  `full-attrs` 因 INVISIBLE 跳过文字块而 ≤）。这同时证明助手覆盖了所有 setter 路径。
- `setColor` 在逐格真彩下**永远不省**（`color_issued == color_attempts`，3,841/3,841），与预期一致：
  每格的背景色和前景色都与上一格不同。它的 guard 只是白付一次比较。
- 对应 §8.4 的 `paint_flags`（5 个 setter = 0.47% 份额）：本改动把该桶里的 4/5 变成两次字段读 + 一次比较。

### 9.7 CPU：ABBA（4 轮 A,C,C,A）+ 帧配对，两轮独立执行

ABBA 每轮 A、C 各 2 块、48 帧/块，比值为「C/A 的 render CPU 均值」（进程 CPU 时钟，`CLOCK_PROCESS_CPUTIME_ID`）：

| 负载 | 轮1 | 轮2 | 轮3 | 轮4 | 轮均值 | A ms/帧 |
|---|---|---|---|---|---|---|
| `full`（run1） | 0.9501 | 0.9854 | 0.9631 | 1.0004 | **0.9747** | 21.90 |
| `full`（run2） | 0.9990 | 0.9954 | 0.9501 | 1.0293 | **0.9934** | 24.49 |
| `mixed`（run1） | 1.0397 | 1.0081 | 0.9818 | 1.0316 | **1.0153** | 19.90 |
| `mixed`（run2） | 1.0124 | 1.0045 | 0.9940 | 0.9932 | **1.0010** | 22.90 |
| `full-attrs`（run1） | 1.0423 | 0.9770 | 0.9874 | 1.0409 | **1.0119** | 28.08 |
| `full-attrs`（run2） | 0.9843 | 0.9924 | **0.8584** | 0.9987 | **0.9584** | 30.16 |

单轮极值 0.8584（−14%）不是改动效果，是共享机被抢占（该轮 A 均值 1,462 ms vs 相邻轮 1,334/1,638 ms）。
ABBA 轮间标准差 0.9–6.7 个百分点。

帧配对（每帧 A、C 背靠背、奇偶帧交换先后，逐 pass 累计并逐 pass 比像素）：

| 负载 | run1（3 pass） | run2（5 pass） | 两轮差 |
|---|---|---|---|
| `full` | **0.9988** | **1.0049** | 0.6 pt，**符号相反** |
| `mixed` | **0.9937** | **1.0032** | 1.0 pt，**符号相反** |
| `full-attrs` | **1.0046** | **1.0014** | 0.3 pt，同为 >1 |

6 个配对比值：0.9937–1.0049，均值 **1.0011**，标准差 **0.0042**。所有块的最终指纹一致、
每 pass `pixel_match=1`。

### 9.8 量级判定（如实）

三条独立上界，都指向「极小」：

1. **计数 × 单次成本**（`evidence/…/notes/paint_setter_microcost.txt` 的旁路微基准）：
   `Paint.setFakeBoldText/Underline/Skew/Strike` 在稳态是 **2.8–3.7 ns/次**，且**设同一个值和来回切换
   一样贵** → Paint 自己没有短路，候选省掉的是整次（快速 JNI）调用，但只值 ~3.5 ns。
   7,679 × 3.5 ns = **26.9 µs/帧**，对 `full` 的 21.90 ms/帧 = **0.12%**。
   再扣掉 `setColor` 白付的 3,841 次比较（≈3.8 µs）→ 净上界 **≈0.10%**。
2. **§8 阶段份额**：`paint_flags` = 0.47%（5 个 setter），改 4/5 → **0.38% 上界**（该桶含计时开销，偏大）。
3. **实测**：帧配对 0.9937–1.0049、均值 1.0011 ± 0.0042，**两轮符号相反**；ABBA 轮间散布 0.9–6.7 pt。

结论：**本轮测不出正的 CPU 收益**，只能说「若有效应，其绝对值 < 0.1–0.4%，低于本实验室对跨实现 A/B
的分辨力」。跨实现 A/B 的分辨力下限本身受**两个类各自 JIT / 代码布局**限制（两轮符号翻转就是这么来的），
这恰好与被测效应同量级——所以这类「省几个 setter」的改动在本实验室**不可判定**，只有计数是确定的。
按用户要求不夸大：它的价值是**可证等价的样板**，不是性能手段；要让 Paint 层产生可测收益，
必须改「调用次数」而不是「调用内部的几个 setter」（§8.8 已给出 6.6–7.4× 的那条路）。

### 9.9 本轮新增边界 / 踩到的坑

- **dex 文件权限**：`classes.dex` 若是 `0600`，`app_process64` **静默 SIGABRT**（rc=134，
  stdout/stderr 全空，看起来像「程序没跑」）。本轮所有 dex 必须 `chmod 444`（`run.py` 一直这么做，
  手工探针踩到了）。两条独立复现：同内容 dex 仅改权限 → 从 abort 变正常。
- **单 `CLASSPATH` 条目**：`CLASSPATH=dexA:dexB` 同样静默 abort。所以「同进程两个实现」只能靠
  同 dex 多类（§9.3），不能靠双 classpath / 子 ClassLoader。
- **§8 的「行为不变门」实际是同一个类的自比较**（本轮查证，未改 §8）：stages 模式的 dex 里只有
  一个 `TerminalRenderer`，而 `run.py` 只把 `inst-dex` 放进 `CLASSPATH`，`runStages` 的两条腿都是
  `new TerminalRenderer(...)`。旁路探针（`notes/stage_gate_identity_probe.txt`）在该 dex 上打印
  `class=com.termux.view.TerminalRenderer same_class_object=true has_lab_hooks=true`——即两条腿都是
  **插桩过的那个类**。所以 §8.3 的那条门证明的是「插桩渲染器确定性」，**不是**「插桩没改变输出」。
  本轮的候选腿改用改名副本，`PAINT_CLASSES same_class=0`，才是真的跨实现比较。
- **跨负载绝对时间不可比**：帧配对里 `mixed` 的 A 腿 26.63 ms/帧 > `full` 的 20.55 ms/帧，与 §5.1
  ABBA 的方向相反（那里 mixed 略快）。原因未查（字形/缩放内容差异），所以本文只引用
  **同负载、同帧序列**的 A/C 比值，不做跨负载绝对时间比较。
- **回归**：本轮改了 `LocalArtRender.java`（新增 `full-attrs` 分支），旧模式实测仍通过——`--mode equiv`
  full/mixed 各 8 帧 `differing_frames=0`；`--mode stages`（mono 字体、4 帧 1 pass 的冒烟）仍跑通并给出
  `paint_flags` 份额 0.65%（单 pass 噪声大，与 §8 的 0.47–0.54% 同量级）。
- 仍未覆盖：GPU/RenderThread、真实帧调度、`TerminalView` 侧的状态重置（本实验室每次 `render`
  都复用同一 renderer 实例，`mPaintStateValid` 的生命周期 = 实例生命周期，与生产一致；但若生产代码
  在别处也动 `mTextPaint`，§9.2 的不变量 1 就必须重新核对——这正是把它写成覆盖断言的原因）。

### 9.10 复现

```sh
cd /data/data/com.termux/files/home/fix/termux-beta-local-art
python3 tools/local-art-render/run.py --mode paintall --frames 48 --rounds 4 --passes 3 \
  --out tools/local-art-render/evidence/paint-state-<UTC> \
  --build-dir ~/.hermes/cache/scratch/termux-art-render/build-paint-<UTC>
# 复现轮（帧配对加长到 5 pass）：
python3 tools/local-art-render/run.py --mode paintall --frames 48 --rounds 4 --passes 5 \
  --out tools/local-art-render/evidence/paint-state-rep2-<UTC> \
  --build-dir ~/.hermes/cache/scratch/termux-art-render/build-paint-rep2-<UTC>
# 只跑门（等价 + 两个负控，不测 CPU）：
python3 tools/local-art-render/run.py --mode paint --frames 48 ...
# 只跑 CPU（ABBA + 帧配对）：
python3 tools/local-art-render/run.py --mode paintcpu --frames 48 --rounds 4 --passes 3 ...
```

证据：`evidence/paint-state-20261031T141955Z/`（主轮：门 + 两个负控 + ABBA + 帧配对 + `notes/`
两条旁路探针）、`evidence/paint-state-rep2-20261031T142338Z/`（复现轮）。
paint DEX `314b5dad9a86eec1…`（167,508 B，35 源文件）；差分源码 `logs/TerminalRendererCand.java`
（`ef5cf874c507c664…`）、负控源码 `logs/TerminalRendererCandBroken.java`（`a77a4773d011367e…`）。
`summary.json.paint_summary` 含每负载的等价记录、逐轮 ABBA 均值、帧配对记录与逐 setter 计数。

**本轮写入范围**：只写了 `tools/local-art-render/**`（`candidate.py`、`java/.../PaintLegs.java`、
`run.py`、`LocalArtRender.java` 的 `full-attrs` 分支、`RESULT.md` 本节、`evidence/paint-state-*`）。
未改生产源码、未 `git add/commit/push`、未 root、未触碰设备状态。
