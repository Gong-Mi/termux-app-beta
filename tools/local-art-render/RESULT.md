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
