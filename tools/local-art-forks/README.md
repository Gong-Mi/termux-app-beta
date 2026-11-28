# 跨 fork ByteQueue 关闭合同（本机真实 ART）

    python tools/local-art-forks/run.py --source /绝对路径/ByteQueue.java \
      --identity owner/repo@完整SHA --out /绝对路径/全新目录 \
      --with-notifyall-control

只读取指定生产源，复制冻结后编译；不执行仓库构建脚本、不取系统包、不运行App。runner 的identity是调用者声明，必须配合外部Git SHA/blob身份核对，不能把字符串本身当已验证来源。

真实生产ByteQueue被编入独立DEX，在本机dalvikvm64（JIT关闭、显式bootclasspath、独占ANDROID_DATA/tmp）运行。SDK仅编译，不进运行DEX。

先将4 KiB队列写满，以线程状态确认生产者确实都在等待，再close：

- single-producer-close：一个生产者应退出并收到写入拒绝；
- multi-producer-close：两个生产者均应退出并收到写入拒绝。

失败时先记录alive/returned，再在finally对本工具自己的队列notifyAll、join。诊断恢复不改变FAIL。可选机制对照只将close内notify改notifyAll，保持其余源相同，必须使单生产者仍PASS、双生产者从FAIL变PASS。

完整CASE/RESULT/SUMMARY、ART runtime身份、rc与计数都核对；基础设施失败不算检出。SHA绑定包括原生产源、实际编译源、驱动和DEX。输入源在运行后须保持原hash。

重要边界：ByteQueue声明单生产者/单消费者。双生产者合同只有在实际fork存在多个可并发写方时才构成产品可达缺陷；某些fork仍将所有写方串在一个主线程，测试FAIL只能登记为原语容量/调用约束，不得写成已复现App竞态。继承自upstream的缺陷与fork新引入的问题须另外按历史归因。该工具不证明PTY/JNI、UI、GPU或某fork完整生命周期已验收。
