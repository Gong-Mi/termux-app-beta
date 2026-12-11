# 本地 ART：缓存效率与吞吐

不安装 APK、不启停当前 App。默认不用 root；需要硬件指令计数时可选 root-only 计数监管器，ART 仍以调用方 app UID 执行。使用固定 Git 提交的真实 terminal-emulator 与 mailbox 源码；输出目录默认取 `$TMPDIR`，未设置时为 `$HOME/.cache/termux-harness`，可用 `TERMUX_ART_PERF_OUTPUT_DIR` 覆盖。每次启动创建新的证据目录；显式 `--build-dir` 必须为空或不存在，不覆盖旧证据。

## 运行

    python3 tools/local-art-perf/run.py --mode calibrate
    python3 tools/local-art-perf/run.py --mode measure --blocks 4
    python3 tools/local-art-perf/parse.py <输出目录中的runs-*.jsonl> --json <summary.json>
    python3 tools/local-art-perf/verify.py <实际单个JSONL路径> --self-test --json <新收据路径>

需要硬件指令计数时显式选择监管模式与 CPU：

    python3 tools/local-art-perf/run.py --mode calibrate --root-perf --perf-cpu 0

`--root-perf` 必须同时显式给 `--perf-cpu`；0 只是本机已实测的可用选择，不是跨设备默认值。先用已知循环校准确认目标 CPU 的计数非零且稳定，再做正式测量。

校准在 A/B/C 功能校验之外，独立启动 7 个 ART 进程；每次运行同一百万次已知循环，比较 instructions 与进程 CPU 时间离散度（CV 和 range/median）。JSONL 保存每个校准回执及汇总。正式测量默认四个 ABBA+AA block、24 个 A/B 进程加一个 C 进程。

verify 核对完整 ABBA+AA 顺序、具名 ART canary、JAR classpath、逐 run 独占 `ANDROID_DATA`/`dalvik-cache`/`TMPDIR`/`java.io.tmpdir`、uid/perf_event_paranoid、结果回执文件、源码/负载身份、退出码、消费帧、缓存清单和 transcript。它校验指令数、user/system CPU 分项与内存字段的状态和值；不可用时只标 unavailable，不计算相应结论或比值。AA 安慰剂取每个 block 首尾两次 A 的比值（不是相邻两次 A），超过 ±3% 即判该收据无效；相邻 A 的比值只作诊断输出。
`--self-test` 在真实收据副本上验证缺 run、失败 ART、假 cache green、错误 block 汇总、消费内容改变，以及缺失/自相矛盾的指令、GC 与 perf 权限回执均被拒绝。`test_protocol.py` 合成协议只验证门，不冒充 ART。

## 三个不同的层

A：真实 TerminalEmulator.append，输入以 4096 B 分块，不经过 worker。

B：生产者 → 真实 ByteQueue → 真实 TerminalParserWorker → TerminalModelFrame →
真实 TerminalRenderMailbox → 测试消费者。输入队列 64 KiB、接收缓冲 64 KiB、解析批预算
32 KiB，匹配 TerminalSession.initializeEmulator。消费者用 0.2 ms park 轮询，
不是 Android View/Choreographer。TerminalOutput/SessionClient 为测试夹具，Session 参数 null。

B 不以“计数稳定几毫秒”判断完成：必须全部字节处理完、真实消费者收到最终 model revision，
再 stop/join worker 与消费者。CPU 区间包含调度、消费、GC、有界收尾，不含 VM 启动。
先用独立实例预热，预热结果不计入测量。

C：同一个真实 TerminalBuffer 上比较 fresh-copy 与 previous+dirtyBits 的生产 capture API。
以真实 row 对象 identity 计复用/新建，并与 fresh-copy 的文本、样式、索引、换行状态逐行对拍；
后续 mutation 后再核旧 snapshot 稳定。不往生产类加入假的 hit 计数。

## CPU 与运行时边界

主 CPU 指标仍由独立 JNI helper 读取 `CLOCK_PROCESS_CPUTIME_ID`，涵盖进程全部线程；正式门拒绝缺失/非正 CPU 或非该 JNI 时钟的记录。同一个 helper 另用 `getrusage(RUSAGE_SELF)` 读 user/system 分项；总时钟是二者之和，正式 bench 缺分项或分项与总时钟对不上（容差 2% 或 10 ms）即拒收。指令计数器只含用户态，所以指令比只与用户态 CPU 比；system 时间单列，不再用总 CPU 与指令直接对读。每个 ART 进程先由 Java `System.load(<libartcpuclock.so>)` 显式加载 JNI 桥；加载失败会抛出具名 `JNI_HELPER_LOAD_FAILED`，不再回落到 `/proc` 时钟。生产 metrics 的 `*_nanos_wall` 仍是 `System.nanoTime()` 墙钟值。

受测 DEX 包在 ZIP/JAR 容器 `classes.jar` 中，不把裸 `classes.dex` 作为 classpath。启动测量前，脚本以同一 DALVIKVM argv/bootclasspath/隔离配置启动独立 canary JAR；只有 `TERMUX_ART_CANARY_MAIN_OK` 写入 canary 回执文件才继续，否则报 `ART_STARTUP_FAILURE`。被测程序把 JSON 写入逐次 receipt 文件，Python 从文件读回构成 JSONL；测量不依赖 ART stdout，标准输出可被吞掉。每个 canary/A/B/C/self-check 进程各有唯一 `ANDROID_DATA`、其下 `dalvik-cache`、`TMPDIR` 和相同的 `java.io.tmpdir`，子环境剔除外层 `LD_PRELOAD`/`LD_LIBRARY_PATH`。

ART 使用显式 bootclasspath、只读 JAR、`-Xallowinmemorycompilation`、默认 `-Xusejit:false`、`-Xnoimage-dex2oat`。JIT 关闭且没有已安装 beta 的 AOT/odex 状态；数字不能外推当前 App 线上速度。A/B 是当前管线结构比较，不是修改前后优化收益，也不是 UI p99 或输入到呈现时间。

## 指令数与可用性

指令数来自 Linux `perf_event_open` 的 `PERF_TYPE_HARDWARE / PERF_COUNT_HW_INSTRUCTIONS`，属性设置 `exclude_kernel=1`、`exclude_hv=1`，只统计用户态。helper 在 measured interval 开始时枚举 `/proc/self/task`，逐线程打开一个计数器并求和；选择此法而非 `inherit` 是因为每个线程的 FD 都可直接读取，且 B 的 parser worker 与 consumer 在计数开始前已启动、因此会被纳入。局限：采样点之后新建的线程不会补计；线程在打开时恰好退出会跳过；若任一活动线程计数器打不开或读取失败，则该次指令数整体标为 unavailable，不以 CPU 时间或其他数据代替。

每次 JSONL 记录 `instructions_status/count`、线程计数、errno 和当时 `perf_event_paranoid`。设备设置可能不同；打开失败时保留状态与权限值。该 sysctl 不是唯一门：Android `security.perf_harden`、SELinux/厂商策略或缺失 PMU 仍可能拒绝事件；真实 `perf_event_open` 成功与否才是本次可用性的判据。装置不修改系统安全属性，也不改用 simpleperf 输出冒充被测计数。`--mode calibrate` 以 7 个独立 ART 进程各运行一百万次确定性小循环，给出 instructions 与 `CLOCK_PROCESS_CPUTIME_ID` 的 CV、范围/中位数。CV ≤2% 才标记指令自检稳定；计数器不可用或超阈值时校准不宣称其稳定。正式门不会为 unavailable 指令数计算 worker/direct 比值或下结论。

### root-only 计数监管器

`--root-perf --perf-cpu N` 下，普通 app 进程仍负责构建和保存全部输出。每次 ART 启动把同一个原生监管器临时复制到 `/data/local/tmp/termux-art-perf-<pid>-<launch>/`，结束后删除；监管器不写结果文件。

监管器先钉住指定 CPU，再 fork。业务子进程在 exec ART 前设置目标 UID/GID、清除 capability、设 `no_new_privs`、关闭非必要继承 FD，并以 seccomp 让后续 `sched_setaffinity` 返回 EPERM。随后 root 只通过两条继承管道接收 BEGIN/END，在测量区间枚举 `/proc/<art-pid>/task`，替 app UID 的线程打开和读取计数器。计数为零、身份不符、CPU 漂移、协议错误、超时或清理失败均拒收，不用 CPU 时间代替。

正式 JSONL 另外保存 `instructions_backend`、`instructions_affinity_checks/failures`、实际 ART argv、监管器返回的 UID/GID、CapEff、no_new_privs、CPU、SELinux context、pid/starttime、超时与清理状态。`affinity_locked=true` 只表示本轮子进程被禁止改变亲和性；它不是 gapless 的外部调度证明。

本机通用 `PERF_COUNT_HW_INSTRUCTIONS` 在 CPU 0 上实测可用，在 CPU 4 和 7 上持续为零，因此 CPU 必须实测选择。root 启动再降 UID 后 SELinux 仍为 `u:r:magisk:s0`，不是已安装 App 的 `untrusted_app` 域；本模式只证明 UID/GID、capability、no_new_privs、文件属主与 CPU 口径，不声称 App 域或生产环境等价。

## 内存、缺页与 GC

每次测量（含 C 和 self-check）记录：

- `VmHWM`：读取 `/proc/self/status` 的 `VmHWM`，单位 KiB。测量开始时尝试向 `/proc/self/clear_refs` 写 `5` 重置峰值，并同时记录 reset 是否成功与起始 HWM；重置成功时反映从测量基线起的进程级峰值，失败时是本进程自启动以来峰值（可能包括 warmup）。VmHWM 是进程级，不区分 A/B 外线程，也不是 Java heap。
- 次要/主要缺页：JNI `getrusage(RUSAGE_SELF)` 在区间前后取 `ru_minflt`/`ru_majflt` 差值，是进程级计数。
- Java 堆分配字节与 GC 次数：反射调用 `dalvik.system.VMDebug.getRuntimeStat("art.gc.bytes-allocated")`、`getRuntimeStat("art.gc.gc-count")`，记录区间差值。ART 私有统计键及口径可能随 Android/ART 配置变化；调用失败会将两项标 unavailable 并附错误，不用结构性复制字节冒充 heap allocation。

正式 verifier 要求字段存在且状态/数值自洽。不可用项保留显式状态；对应汇总标为拒绝结论，指令比值在任一 block 缺样时不计算。旧 JSONL 缺新字段，不兼容正式 verify（需重新测量）。

## 可移植前置条件与工具查找

需要本机 Android 64-bit `dalvikvm64`、可读 boot JAR、`android.jar`、JDK（`javac`、`java` 和 `include/jni.h`）、D8、以及能包含 JDK JNI 头的 `clang`。不需要 NDK、不下载依赖。工具优先级和环境覆盖：`JAVA_HOME` 指定 JDK；`JAVAC`/`JAVA` 可覆盖可执行命令（可带参数）；`D8` 可指定 D8 命令，或 `D8_JAR` 指向 d8.jar，未设时从 `ANDROID_HOME/build-tools/*/lib/d8.jar` 查找；`CLANG` 覆盖 clang 命令；Android SDK 根目录由 `ANDROID_HOME` 指定。未设置工具变量时使用 PATH/SDK 默认查找。输出根目录可由 `TERMUX_ART_PERF_OUTPUT_DIR` 覆盖，否则按 `$TMPDIR`、`$HOME/.cache/termux-harness` 顺序取值。

## 已验收的缓存合同（80×24）

    场景                     复用行  新建行
    首次 capture                 0     24
    idle/nochange               24      0
    sparse 单行修改             23      1
    full-fill                    0     24
    scroll 环形映射改变          0     24
    viewport 上移               23      1
    viewport 移回               23      1
    blockCopy 三行              21      3
    resize 全脏                  0     24

每项须满足缓存内容等于 fresh-copy，旧 snapshot 在后续修改后稳定。
稀疏/局部变化确实复用；全屏填充、当前滚动映射变化、全脏 resize 没有行复用收益。
不声称 idle capture 零分配：顶层 snapshot、row 引用数组、internal-row 数组等仍分配。

UTF-16/style 字节按真实数组长度作结构计数；column-start 字段表示新建表大小，不是复制旧表。
scanned_chars_for_column_starts 是以 getSpaceUsed() 推算的扫描上界，不是插桩指令次数。
总字节同时包含复制 text/style 和新建 column-start 表，不是 heap/GC 精测。
C 时间是单次墙钟，只供调试，不据此给确定的速度提升倍数。

## 父级串行测量（历史记录；不是当前 HEAD 的本轮结果）

源：0b5e92864888b5c960b013d6a72bf48b7353d157；每次固定 1 MiB 混合负载。
4 个 ABBA+AA block，24 次独立 ART 执行，全部 transcript 相同。

- ABBA direct CPU 中位数 1088.034544 ms，worker 1161.717042 ms。
- CPU 吞吐中位数 direct 0.9638878353 MB/s，worker 0.9026119289 MB/s。
- 配对 worker/direct CPU 比中位数 1.0738941782，bootstrap 95% 区间 [1.0242901846, 1.1045226855]。
- A/A 比中位数 0.9793529279，bootstrap 区间 [0.9532633754, 1.0309953676]。

只有四个独立 block，区间仍是小样本；有管线附加成本证据，不支持“整个 App 慢了这个比例”。
原始 JSONL、逐次 stdout/stderr、构建输入哈希及 verified.json 随父级证据目录保存。
未覆盖真实 PTY、View/IME、RenderThread/GPU、列变化/扩容的慢 resize、alternate screen、JIT on。
