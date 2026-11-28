# 真实 Session / Handler / callback 交接合同

    python tools/local-art-session/run.py --out /绝对路径/全新目录

固定生产源码为 `4e29b7f90c5405dca05afa4212e81396d93ba610`（终端生产代码与 `0b5e9286` 相同）。通过 Git archive 冻结，javac/D8 编译，`app_process64` 提供真实 ART、main Looper/Handler。Session 必须在 main Looper 线程构造；driver 只负责屏障与观察。

无 APK 安装、无前台、无现有会话、无 root。JNI 仅用显式 no-op stub 满足 cleanup 的符号，不创建 PTY，不把此腿当 JNI/PTY 验收。真正生产 JNI/独立 PTY 合同在 `tools/local-art-pty`。

三例：

- `session-terminaloutput-bypasses-main-wrapper`：向真实 parser 喂 BEL、title、OSC color、OSC52 copy、cursor 更新；逐项记录 callback 线程与 emulator monitor。构造期的颜色回调必须先清掉，避免把初始化时的 main 回调当成后续 parser 回调的正控。基线中 title/bell/colors/copy 走 raw mClient、在 parser 线程并持模型锁；text/cursor 经过 wrapper 在 main。隔离源码将五个 raw 转发点改走 mEmulatorClient 后该合同由 FAIL→PASS。
- `detach-reattach-frame-handoff`：detach 清缓存/拒绝 capture；分离期间仍解析；显式触发后新 sink 得到新内容；旧 route 不得改当前缓存。删除 detach 行为的隔离负控必须 FAIL。
- `client-handoff-queued-text-vs-finish`：真实 Handler 队列积压期间换 client，刻画已排队旧 text 仍到旧 wrapper、后续 text/finish 到新 client，finish 恰好一次且在 main。此 PASS 只证明该实际路由/顺序合同，不表示旧 Activity 接收迟到 callback 一定安全；业务 lifecycle 需要另查。

stdout 的 runtime、CASE 名单、rc、failure 行数及检查项存在性均核对；完整结果与两个控制都满足预期才给 `RAN`。它表示有效实验、包括已检出的 FAIL，不表示产品无竞态。fixture 最后关闭自有队列并检验 worker 真正退出。

生产客户端已经在部分回调中自行 runOnUiThread（例如标题和背景色），因此“callback 在 worker”不能直接写成已安装 App 已崩溃。未实跑 Activity/SoundPool 生命周期；回调契约偏差、可达的业务共享状态风险与实际 App 崩溃必须分层。
