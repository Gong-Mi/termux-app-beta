# 真实 ART / TerminalSession / PTY 关闭交接合同

本工具只构建冻结的终端生产源码和独占 PTY peer。使用本机 `app_process64` 的真实 framework、Looper、Handler、TerminalSession、生产 `termux.c` 与独立内核 PTY；不安装 APK，不 root，不调用正在运行的 App，不显示窗口，不进入现有会话，不下载系统包。

运行：

    python tools/local-art-pty/run.py --out /绝对路径/全新目录
    python tools/local-art-pty/run.py --variant writer-close --out /绝对路径/另一个全新目录

源身份固定为 `0b5e92864888b5c960b013d6a72bf48b7353d157`。runner 通过 Git blob 冻结输入后编译，记录源码、驱动、native library、peer、DEX 的 SHA-256，以及各阶段命令、rc、完整 stdout/stderr。SDK/annotation 只供编译，不打入运行 DEX。必须在包含该提交的仓库内执行。

五个具名合同（前四个为真实 PTY，最后一个为当前 ART 的流所有权刻画）：

- `normal-pty-tail-close`：实际 child 输出192行后退出；逐行核尾输出、退出码23、最终完成横幅、主 Looper 回调恰好一次、worker 与所有 IO 线程退出、PTY fd 数量归零。
- `real-pty-writer-exit-paste`：实际 child 暂不读 stdin；1 MiB paste 填满内核 PTY 与4 KiB用户队列，确认 worker 在 ByteQueue.write 等待且 getter 被 emulator monitor 阻塞，再让 child 自然退出。测量窗口中观察 child reap、writer 栈、FINISH 计数、主 Looper 心跳与回调。
- `real-pty-backpressure-resume`：同样先建立真实背压，再让 child 恢复读 stdin；peer 对1 MiB中的每个字节核为 `P`，成功后回传标记并退出。它是“背压能正常解除”的正控，不以无输入的冷启动替代。
- `injected-writer-error-then-exit`：显式向本工具自己的 output descriptor 注入 close-and-signal，确认真实生产 writer 退出，再让 child 自然退出。此腿是传输故障注入，不冒充自然错误频率。
- `descriptor-ownership`：对本进程自己打开的 `/dev/null` descriptor 分别构造 FileInputStream/FileOutputStream，close 流后用真实 Os.fstat 检查 descriptor 是否仍开着，再由工具自己关闭。当前 ART 两者都不关闭显式传入的 descriptor；不能套用通用 JVM 的“流必然拥有 fd”来报告双 close。

基线实测：正常尾输出和恢复读取两例PASS；自然退出卡住及注入writer错误两例FAIL。`writer-close` 只在隔离源码中给writer finally增加输出队列close，并把close单唤醒改为notifyAll；它让注入writer错误例由FAIL变PASS，但自然退出时writer仍卡在native write，故不能当作完整修复。

诊断恢复与合同分开：先记录测试窗口结果，再仅对独占descriptor调用平台 `IoBridge.closeAndSignalBlockedThreads`，封闭独占队列并join owned线程。该隐藏API仅用于实验恢复，不是建议合入产品的API。恢复后的完成回调不计作原合同成功。每个peer有有界生命期；不使用通用pkill。

`result.json` 的 `SEMANTIC_FAIL_PRESENT` 表示完整执行且发现失败，不表示产品验收通过。缺少runtime、CASE/RESULT/SUMMARY、计数不一致、进程异常、构建失败都归基础设施失败；第一版清理不完整的旧证据不得当有效竞态验收。

证据上限：这是当前UID/本机ART/独立PTY上的真实生产终端类实验，不是已安装 APK、Activity/Service、TerminalView、显示合成或GPU端到端。固定窗口中的不完成配合具体等待环证明该交错的阻塞，不推断自然出现频率。
