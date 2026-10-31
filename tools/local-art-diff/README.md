# 本地 JVM / ART 局部差分实验室

本实验室不是 Android 模拟器，也不是安装到设备中的另一份 Termux。
将选定的真实生产源码和同一份合同驱动编译为各自独立的 JAR / DEX，
在本机新建 JVM / ART 子进程中执行相同输入，比较实际消费结果。

## 首个切片：TerminalRow 缓存与字符写入

- 共享依赖基线：`0b5e92864888b5c960b013d6a72bf48b7353d157`。
- 参考侧：`48926c2932e54ee76d72dc825e871843227df275` 中的 `TerminalRow.java`，即列边界缓存引入前的真实源码。
- 候选侧：所选候选提交中的 `TerminalRow.java`；不默认读取正在编辑的生产工作树。
- 两侧 `WcWidth.java`、`TextStyle.java` 取相同共享基线，避免同时更换依赖造成归因混淆。
- 三个生产类均不需要 Android framework stub。参考侧私有的宽字符探测通过反射调用，不修改参考源码可见性。

这是一颗类的局部替换实验，不是将整份历史 App 与当前 App 作比较。
同版本号、同签名、编译成功或进程退出码为零均不能代替差分验收。

## 合同与结果

固定九项具名案例：

1. `row-ascii`
2. `row-unicode`
3. `row-overwrite`
4. `row-copy-clear`
5. `row-random-8`
6. `row-random-13`
7. `row-random-24`
8. `row-random-40`
9. `row-random-80`

验证对象包括构造/清空、字符写入、同宽与异宽覆盖、区间复制、样式、
实际 UTF-16 文本、每列字符索引和宽字符探测。
固定样例必须对照独立预期；扫描结果还须对照不使用缓存的原始扫描算法。
只比较两侧相同会漏掉共同错误，故两侧自校验失败不能记为通过。

随机案例限定为可由合法 UTF-8 产生的码点，不生成孤立 surrogate。
宽字符写到最后一列的拒绝行为与后续有效行状态应分别测试，不能把拒绝后的不完整状态当作合法输入继续使用。

每项 `CASE` 输出实际消费状态的摘要；固定完整清单与 `SUMMARY` 对账。
运行器拒绝空输出、缺例、重复例、额外例、错误摘要、失败例、错误总数、
缺运行时身份、非零退出和超时。包装测试的合成协议文本只验证包装，不是 ART 行为证据。

## 本机运行

使用 Python 标准库，不需要安装 Python 第三方依赖，也无需 Gradle 构建整个 APK。
需要本机已有的 `java`、`javac`、Android SDK 的 D8/R8 JAR 和 `android.jar`。
ART 执行需要显式选择和授权：

    python3 tools/local-art-diff/run.py --runtime both --authorize-local-art

只执行 JVM：

    python3 tools/local-art-diff/run.py --runtime jvm

测试包装判据：

    python3 -m unittest discover -s tools/local-art-diff -p 'test_*.py' -v

候选局部源码可以通过 `--candidate-row` 提供，运行器先冻结副本并记录哈希。
这也是负控入口：只修改隔离副本中的生产结果，不改真实生产源码或驱动预期。
输出目录须为空或全新；不覆盖旧证据。默认输出位于 `TMPDIR` 下的独占目录。
具体选项以 `python3 tools/local-art-diff/run.py --help` 为准。

## 隔离与副作用边界

- 不使用 `su`，不安装/卸载 APK，不启动/停止已安装 App，不修改属性、挂载或系统服务。
- 不借用 Termux 包装脚本的共享 ART 缓存；ART 使用独占 `ANDROID_DATA`、`dalvik-cache` 与临时目录。
- 参考和候选分别运行在新进程，同名生产类不共享类加载状态。
- 编译输入、源码提交、源码/驱动/工具/JAR/DEX 哈希、进程参数和原始 stdout/stderr 应随结果保存。
- 这些目录隔离是可重复性措施，不是防恶意候选代码的安全沙箱。候选以调用者 UID 运行，仍拥有该 UID 的权限；只运行可信、审过的源码。
- 不把目录隔离说成完整 Android App 身份、SELinux/Binder 或系统状态隔离。

## 可扩展面与不能外推的结论

适合继续做局部合同差分：`WcWidth`、`TerminalBuffer`、不可变快照、
字节队列、mailbox/generation、选择区坐标和可脱离 Android 对象的调度状态机。
每扩一个对象都应明确依赖闭包、具名输入和实际消费输出，不能只把更多类编进去就宣布覆盖。

裸 ART 中运行纯逻辑，证明的是这些真实字节码在该 ART 上的行为。
仅将 Handler/Canvas 类型放进 classpath，不等于执行了真实 Looper 或完成 Android framework native 注册。
真实 PTY/JNI、Looper、Canvas 像素可另建显式环境驱动；Activity、Service、IME、剪贴板权限、
RenderThread/GPU/SurfaceFlinger 与屏幕呈现仍需各自的运行证据。

本切片不证明整个 beta 正确，不证明所有输入全域等价，也不提供性能收益结论。
性能需另做受控 CPU 时间对比、A/A 对照及 Android 图形层测量。
