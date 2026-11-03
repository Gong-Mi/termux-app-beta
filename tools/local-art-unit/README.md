# local-art-unit — 在设备真实 ART 上跑仓内 Java 单测

```sh
python3 tools/local-art-unit/run.py --module terminal-emulator --out <全新目录>
python3 tools/local-art-unit/run.py --module terminal-view --out <全新目录>
```

## 做什么

1. `git show` 从固定提交（默认 0b5e9286）冻结模块源码，绝不读热工作树。
2. main 源码 `javac --release 8`（与生产一致），测试源码 `--release 11`
   （允许 `List.of` 等测试侧 API；生产路径不受影响）。
3. 全部类 + JUnit4/hamcrest 一起 D8 成一个 DEX；`--release 8` 的 main 与
   `--release 11` 的测试分离编译，R/build-variant 缺口用 compile-only 桩补齐
   （桩只进编译 classpath，不进运行时 DEX）。
4. 每个测试类一个 `app_process64` 进程，入口 `ArtJUnitMain`：先
   `Looper.prepareMainLooper()` 再调 `JUnitCore.main`——裸 app_process64 没有主
   Looper，构造 Handler 的测试在真实 Handler 合同下必须这样起。

## 门与输出

- 每类 `OK (N tests)` / `Tests run: X, Failures: Y` 原文落 `<out>/logs/<类>.log`；
  机读汇总在 `<out>/SUMMARY.json`（schema `local-art-unit/1`），含 rev、DEX
  SHA-256、逐类状态、总测试数、失败数。
- helper 基类（TerminalTestCase）/ benchmark main（PerfProfileMain）被当测试跑
  会报 NO_TESTS/FAILURES，属口径问题，须在汇总里单独列，不计产品失败。

## 环境边界（会被误读的地方）

- 必须从终端 shell 跑本脚本。**从常驻 Python 内核起 app_process64 会出现 rc=0
  空输出**（实测：缺 ANDROID_DATA 是其一因）；脚本自己补 ANDROID_DATA，但宿主环境
  仍以终端为准。
- 这是单测级 ART 保真：真实 Handler/Looper/framework 类，不是装机 APK、模拟器
  或整机性能验收。
- 设备共享状态下跑分时只作存在性证据，不作性能数。

## 今日基线（rothko / Android 16 / 0b5e9286）

- terminal-emulator：35/36 类 OK，235 测试通过（唯一 FAILURES=TerminalTestCase 基类）。
- terminal-view：11/11 类 OK，57 测试通过。
