# mailbox 发布/统计交接竞态探针

仅编译并执行固定源码中的真实 `TerminalRenderMailbox`、`RenderFrameMetrics` 和 `FrameRevision`。
测试驱动提供不可变 revision frame 与调度屏障，不复制 mailbox/metrics 实现。

运行：

    python3 tools/local-art-mailbox/probe.py --runtime both --authorize-local-art

调度：消费线程先持有 metrics monitor；生产线程真实执行 `publish()`，写入 AtomicReference slot 后阻塞在 metrics 更新；消费线程通过真实 `acquireLatest()` 得到该 frame 并 ACK，然后读取同一个锁保护下的 `snapshot()`。释放 monitor 后生产者继续更新，再检查稳态正控。

实测基线：`0b5e92864888b5c960b013d6a72bf48b7353d157`。
JVM 与本地 ART 均出现：

    中间态：published=0 drawn=1 lastPublished=-1 lastAcked=7 consistent=false
    稳态：  published=1 drawn=1 lastPublished=7  lastAcked=7 consistent=true

源位置：`TerminalRenderMailbox.publish()` 在 slot `getAndSet()` 后调用 `mMetrics.publish()`；`RenderFrameMetrics.ack()` 可先于后者发生，`isConsistent()` 将这种合法交错判为不一致。

结论仅为统计交接非原子的确定性复现。它不证明屏幕内容丢失、真实呈现次序错误、自然运行频率或用户 App 此刻正在遭遇该交错。原子读取 metrics 本身不能弥补 mailbox slot 与 metrics 更新之间的跨对象事务缺口。

本地 ART 使用只读 DEX、独占缓存与临时目录，当前调用 UID，不用 root，不安装/启停 App。运行配置关闭 JIT，并显式允许无 boot image 的内存编译；不是已安装 beta 的 AOT/JIT 状态认证，也不提供性能结论。

状态 `DIAGNOSTIC_RACE_REPRODUCED` 表示发现已复现，不是产品通过。保存的 `report.json`、每阶段 argv/退出码和原始 stdout/stderr 为该次证据。首次缺少 bootclasspath/allowinmemory 参数导致的 ART 启动 abort 应保留为环境失败，不能算竞态结果。
