# 本地真实 ART：Termux parser-worker / sink / 生命周期竞态探针

基准提交：`0b5e92864888b5c960b013d6a72bf48b7353d157`（工作树 `fix/termux-beta-local-art`）。
本目录只包含探针、构建/运行入口和说明；生产源码未修改。

运行器从固定 Git blob 冻结 `terminal-emulator` 的全部生产 Java 源码及驱动副本，再原样编译；不拿热工作树冒充已钉提交。另加上
`terminal-view` 中三个纯 Java 类（`TerminalRenderMailbox`、`RenderFrameMetrics`、
`TerminalRenderSessionGate`），在设备本机 `dalvikvm64`（真实 ART，非模拟器）中运行。
不使用 Android framework stub 替代生产类，不 dex/打包 `android.jar` 或 annotations。
驱动使用 `null` 的 `TerminalSession`、真实 `TerminalParserWorker`/`TerminalEmulator`/
`ByteQueue`，以及测试侧的 `TerminalSessionClient`/`TerminalOutput`/`TerminalFrameSink` fixture。
关键交错由 `CountDownLatch`/`CyclicBarrier` 控制；线程状态观测使用有界等待，不把随机跑几次未失败当作无竞态。运行器核对具名结果清单、SUMMARY 与进程退出码，并将负控失败记为验收失败。

## 运行入口

```sh
# 一键构建 + 真实 ART 运行全部合同 + 负控，证据写到独占目录
python3 /data/data/com.termux/files/home/fix/termux-beta-local-art/tools/local-art-races/run.py

# 只构建
sh .../tools/local-art-races/build.sh /abs/build-dir

# 构建后单跑一例
sh .../tools/local-art-races/run.sh /abs/build-dir append-coalesce-last-bytes
```

`run.py` 默认输出到 `~/.hermes/cache/scratch/termux-art-races/run-<时间戳>/`，
其中 `report.json` 汇总合同、逐例 OBS、源码/DEX 哈希、进程 argv、rc 和负控；
`build/base/run/stdout.log`、`stderr.log` 是原始输出。

ART 启动配方（本轮已验证可运行的组合；未证明其它组合均不可用）：

```
dalvikvm64 -Xallowinmemorycompilation \
  -Xbootclasspath:<9 个成员> -Xusejit:false -Xnoimage-dex2oat \
  -Djava.io.tmpdir=<独占 tmp> -cp <classes.dex> com.termux.terminal.ArtRaceProbe <case|all>
```

9 成员：`core-oj`、`core-libart`、`okhttp`、`bouncycastle`、`apache-xml`、
`core-icu4j`、`framework`、`framework-graphics`、`ext`（绝对路径见 `run.sh`）。
仅向子进程设置 `ANDROID_DATA`、`TMPDIR`，并移除 `LD_PRELOAD`/`LD_LIBRARY_PATH`/`CLASSPATH`。
额外设置 `ANDROID_ROOT`/`ANDROID_ART_ROOT`/`ANDROID_I18N_ROOT`/`ANDROID_TZDATA_ROOT`
在本机导致 rc=134、stderr 为空（已记录，勿再加）。

## 实测结果（证据 run-20261031-162038）

运行时身份：`RUNTIME vm.name=Dalvik vm.version=2.1.0 runtime.name=Android Runtime uid=10717`
（当前 Termux uid，无 root）。进程 rc=1，因为有一个合同按预期 FAIL；构建、ART 启动、
协议输出均正常。

| 合同 | 结果 | 关键实测 |
|---|---|---|
| `append-coalesce-last-bytes` | PASS | 首批 32768 字节发布时阻塞，生产者补写最后 1024 字节并折叠 append；FINISH 前第二个 append 帧已含 `TAIL-END!`，`inputBytes=40960`、`appendCommands=2`；随后 FINISH 强制终帧也含 tail，`finishCommands=1`、`stopCommands=0` |
| `finish-backpressured-final-frame` | PASS | slot 占用时第二批次不发布（published=1）；FINISH 强制发布最终帧，`inputBytes=15`，最终帧含 HELLO/WORLD/FINAL 和 `Process completed`，`finishCommands=1`，`onSessionFinished` 一次、参数为 null |
| `stop-duplicate-join` | PASS | 25 轮，每轮 3 个线程同时 `stop()`；每轮 `stopCommands=1`、真实 join，bad_rounds=0 |
| `viewport-merge-resize-clamp` | PASS | 8 线程+主线程请求折叠成 1 个 viewport 命令，发布帧 topRow 仅 `[0,-7]`；缩到 4 行后 `-1000` 被钳到 `-57`（activeTranscriptRows=57） |
| `sink-swap-generation-handoff` | PASS | 旧路由已通过 generation 检查后被 park，换 sink 后该帧被 generation gate 拒绝 1 次；新路由收到含 `AFTER-SWAP` 的帧；detach 后不发布（0 次），重新挂接后需一次 `requestResize` 触发才发布，帧含 detach 期间解析的 `DETACHED` |
| `paste-backpressure-head-of-line` | PASS | paste 填满真实 4 KiB 输出队列后 worker `WAITING`，UI getter `BLOCKED`，FINISH 在 200ms 内未越过；close 队列后 finish/getter/worker 全部恢复 |
| `paste-writer-exit-without-close` | **FAIL** | writer 退出且不 close 队列后，队列再次填满；FINISH 1.2s 内未执行（finishCommands=0），worker 仍 WAITING；诊断性 close 后才完成 |

### 已确认缺口：大 paste + 输出 writer 异常退出 → worker/FINISH 永久卡住

这是生产队列/锁交互合同，不是“随机跑几次没崩”的推测：

1. 主线程/UI 入队 `MSG_PASTE`（>4 KiB）与随后的 `MSG_FINISH`（进程已退出、reader 已结束）。
2. worker 取到 `MSG_PASTE`，在 `synchronized (mEmulator)` 内执行
   `TerminalEmulator.paste()`（`TerminalEmulator.java:2680`）→
   `mSession.write(text)` → `TerminalSession.write()`（`TerminalSession.java:404-408`）→
   `mTerminalToProcessIOQueue.write()`（4 KiB，`ByteQueue.java:70-117`）。
3. 队列写满 4096 字节后，worker 阻塞在 `ByteQueue.java:81-87` 的 `wait()`。
4. PTY 输出 writer 线程在 `termOut.write()` 收到 `IOException`（子进程退出后的典型路径），
   `finally` 只关闭 `FileOutputStream`（`TerminalSession.java:373-386`），**不关闭
   `mTerminalToProcessIOQueue`**；队列保持 open 且仍有 4096 字节。
5. 唯一的队列关闭点是 `cleanupResources()`（`TerminalSession.java:737-746`），
   而它只由 worker 的 `processFinish()` 调用（`TerminalParserWorker.java:333`）。
   `MSG_FINISH` 排在同一 FIFO 的 `MSG_PASTE` 之后，永远轮不到。
6. `stop()` 也不能救：它只入队 `MSG_STOP`（`TerminalParserWorker.java:77-84`），
   不会中断阻塞在 `ByteQueue.write()` 的 worker；`ByteQueue` 还吞掉
   `InterruptedException` 继续 `wait()`。

实测（5/5 次相同，固定交错）：`finishCommands=0`、`stopCommands=0`、`worker_alive=true`、
worker 状态 `WAITING`、`onSessionFinished` 未触发；只有诊断性 `queue.close()` 后
`finishCommands=1` 且恢复。在该夹具与交错下，writer 退出后无人消费队列，worker 和完成回调停滞；源码显示正常 FINISH 路径无法自行打破这个依赖环。真实 PTY 上同一窗口的可达性与自然发生频率尚未实跑确认，不能把 1.2 秒的合同超时写成已观测到实际 App 永久卡死。
本探针用 fixture 复现 writer 的 `IOException` 退出路径（无法构造真实 `TerminalSession`，
其构造需要已注册的 main Looper/Handler）；worker、`ByteQueue`、`paste` 调用链是真实生产类。

未修生产代码。建议方向（未施工、未验证）：在 `TerminalSession` 中为 writer 退出路径增加
“关闭/封印输出队列”的单一 owner，或把 `paste` 的输出写入改为可取消/有界的非阻塞提交，
使 FINISH 不依赖同一 worker 先解开一个无人消费的队列。

## 源结果变异负控

`run.py` 自动在独占副本（`out/negative-control/src/...`）删除
`TerminalParserWorker.processAppend()` finally 块中的重新调度：

```java
if (!mStopped && !mStopRequested.get() && mInputQueue.hasData()) {
    scheduleAppendIfNeeded();
}
```

生产文件字节不变（`report.json` 记录前后 SHA-256 相等）。结果：

- 编译成功、ART 启动成功（有 `RUNTIME` 行）；
- 具名合同 `append-coalesce-last-bytes` 由 PASS 变为 **FAIL**；
- FINISH 前实测 `inputBytes=32768`（而非 40960）、`appendCommands=1`、
  `secondAppendFrameBeforeFinish=false`、`frameHasTailBeforeFinish=false`。

即 `semantic_rejection=true`，不是编译失败或启动失败。该 finally 复查确实是让
“publish 期间折叠的 append”在 FINISH 之前重新调度并发布尾帧的承重代码。
注意变异后 FINISH 的排空循环仍会读到剩下的 8192 字节（`finalInputBytes=40960`、
最终屏含 tail），所以本负控证明的是调度/可见性合同失败，不是“FINISH 之后仍永久丢字节”；
如果 shell 继续运行而不 FINISH，最后一批字节会一直停在队列里等下一次命令。

## 第二轮：上下游 13 例（证据 termux-art-races-r2-01，6 新增合同）

新增 6 例，合计 13 例：9 PASS / 4 FAIL。两条负控均按预期检出（append 复查删除 → FAIL；
ByteQueue close 改 notifyAll → 队列病例由 FAIL 翻为 PASS，归因钉死在 notify 机制上）。

### 新确认缺陷（3 个 FAIL）

1. **`queue-close-single-notify-two-producers`（FAIL）**：`ByteQueue.close()` 只 `notify()`
   （`ByteQueue.java:15-18`）。实测：4 KiB 队列写满，两个生产者都 WAITING，`close()` 后
   p1 退出、p2 永远停住。隔离副本把 `notify()` 改 `notifyAll()` 后同例两生产者都退出（FAIL→PASS）。
   App 侧可达性：4 KiB 输出队列有两个真实生产者（worker 的 paste 路径、主线程 IME/键盘的
   `session.write`/`writeCodePoint`），两个都堵在满队列时 close 只放一个；输入队列只有 reader
   一个写方，双生产者形态在该队列不成立。

2. **`reader-worker-writer-three-way-wedge`（FAIL，上轮下游死锁的上游腿）**：writer 异常
   退出不关队列 → worker 堵在 paste（持 emulator monitor）→ 生产形态 reader 把 64 KiB 输入队列
   写满后堵在 `queue.write()`（WAITING，65536 字节）→ FINISH 排在 paste 后永不执行
   （finishCommands=0、无完成回调）。生产 reader-timeout 路径的等价操作（置 stop 标志 + 关流）
   之后 reader 仍未退出：`mProcessReaderStopRequested` 只在迭代间检查，堵在 write 里永远看不到；
   该路径也不关闭输入队列。只有诊断性 `queue.close()` 后 reader 与 FINISH 才双双恢复。

3. **`stop-before-finish-drops-finish`（FAIL）**：`stop()` 置 `mStopRequested` 后，
   `requestFinish()` 在 `enqueueControl` 入队口被静默丢弃：stopCommands=1、finishCommands=0、
   无完成回调、无完成横幅。生产代码当前没有 `mParserWorker.stop()` 调用方（grep 仅测试调用），
   属潜伏生命周期缺口——任何未来的 stop 调用方都会在 finish 之前静默吞掉完成路径。

### 新钉住的正确行为（3 个 PASS）

- **`finish-then-stop-clean-exit`**：FINISH 先到时正常完成一次；其后的 stop() 入队的哨兵
  不会被已死循环消费，stopCommands=0，完成回调恰好一次。
- **`client-handoff-post-handoff-delivery`**：worker 卡在 paste 中时 `setClient` 换客户端
  （镜像 `TerminalSession.updateTerminalSessionClient` 路径，经真实
  `TerminalSessionClientMainThreadWrapper`），解除卡点后的 text/finish 事件全部只到新客户端
  （A=0 事件，B=text+finish）。worker 侧 volatile 换路由行为正确。
- **`republish-carries-dirty-after-consume`**：slot 占用期间 append 只记 dirty 不做快照；
  消费者 onFrameConsumed 后 republish 帧确实携带被跳过的内容（FIRST+SECOND 均在）。

### 源级缺口（不实跑，如实标注）

- `TerminalEmulator.mClient` 是裸字段（`TerminalEmulator.java:179`），
  `updateTerminalSessionClient()`（:350-352）从主线程直接写、不持 monitor；而 worker 在
  `synchronized(mEmulator)` 内回调时读它。写方与读方无 happens-before，属 JMM 形式缺口。
  本机 ART/arm64 上未构造出确定性读旧值的运行证据，记为待修，不计入运行发现。

## 边界与未做

- 不证明真实 PTY 设备饱和；`paste-*` 用真实 `ByteQueue` + 显式输出 fixture（无消费者 /
  一次性读取后退出）制造背压，属于生产队列/锁交互复现。
- 未构造真实 `TerminalSession`（需要真实 framework Looper/Handler）；因此
  `TerminalSession.setFrameSink()` 的匿名 wrapper 与 `updateTerminalSessionClient()`
  的并发行为没有在 ART 上直接执行。sink 合同验证的是真实 worker + 真实
  `TerminalRenderSessionGate` + 真实 mailbox，view 侧 sink 逻辑按 `TerminalView.java:340-378`
  镜像实现。
- 并发 `requestViewport` 本身没有全序；探针让 8 个写者先完成，再由主线程做确定性的
  最后一次写，验证的是 worker 的“合并 + clamp”，不是多写者的先后语义。
- 未覆盖：真实 PTY/JNI、Canvas/GPU、Activity/Service 生命周期、mailbox metrics 计数交错
  （父任务独立负责）、超过固定交错序列的长时压力。
- 单设备、单 ART 版本（Dalvik 2.1.0）；结论只针对该运行时上的这些字节码与交错。
