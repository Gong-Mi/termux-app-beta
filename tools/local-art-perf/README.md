# 本地 ART：缓存效率与吞吐

不安装 APK、不启停当前 App、不用 root。将固定 Git 提交的真实 terminal-emulator 与 mailbox
源码编译为 DEX，使用独占缓存/临时目录。默认输出是 TMPDIR 下的新目录；显式 --build-dir
必须为空或不存在，不覆盖旧证据。

## 运行

    python3 tools/local-art-perf/run.py --mode calibrate
    python3 tools/local-art-perf/run.py --mode measure --blocks 4
    python3 tools/local-art-perf/verify.py <实际单个JSONL路径> --self-test --json <新收据路径>

verify 核对完整 ABBA+AA 顺序、逐 run 源码/负载身份、ART 身份、退出码、全部输入字节、消费帧、
缓存清单、最终 transcript，再以配对 block 重算 CPU 比值和 bootstrap 区间。
--self-test 在真实收据副本上验证缺 run、失败 ART、假 cache green、错误 block 汇总及消费内容改变
均被拒绝。test_protocol.py 的合成协议只验证门，不冒充 ART。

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

主指标是自己的 JNI helper 读取 CLOCK_PROCESS_CPUTIME_ID，涵盖进程全部线程。
正式门拒绝缺失/非正 CPU 或非该 JNI 时钟的记录。生产 metrics 的 read/append/snapshot/publish
nanos 使用 System.nanoTime，单独标 wall，不冒充线程 CPU。

ART 使用显式 bootclasspath、只读 DEX、-Xallowinmemorycompilation、-Xusejit:false、
-Xnoimage-dex2oat。JIT 关闭且没有已安装 beta 的 AOT/odex 状态；数字不能外推当前 App 线上速度。
A/B 是当前管线结构比较，不是修改前后优化收益，也不是 UI p99 或输入到呈现时间。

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

## 父级串行测量

源：0b5e92864888b5c960b013d6a72bf48b7353d157；每次固定 1 MiB 混合负载。
4 个 ABBA+AA block，24 次独立 ART 执行，全部 transcript 相同。

- ABBA direct CPU 中位数 1088.034544 ms，worker 1161.717042 ms。
- CPU 吞吐中位数 direct 0.9638878353 MB/s，worker 0.9026119289 MB/s。
- 配对 worker/direct CPU 比中位数 1.0738941782，bootstrap 95% 区间 [1.0242901846, 1.1045226855]。
- A/A 比中位数 0.9793529279，bootstrap 区间 [0.9532633754, 1.0309953676]。

只有四个独立 block，区间仍是小样本；有管线附加成本证据，不支持“整个 App 慢了这个比例”。
原始 JSONL、逐次 stdout/stderr、构建输入哈希及 verified.json 随父级证据目录保存。
未覆盖真实 PTY、View/IME、RenderThread/GPU、列变化/扩容的慢 resize、alternate screen、JIT on。
