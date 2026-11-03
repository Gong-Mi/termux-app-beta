# 伪 CI 计划：local-art-unit 的设备侧回归门

## 为什么进不了真 CI

GitHub Actions 没有这台设备的 ART：CI 的 x86 模拟器跑的是另一套 ART/框架，
证明不了 rothko（Android 16、MT6989、当前厂商镜像）上的行为。设备侧 ART 单测
只能在真机上跑，所以它永远是一个本地仪式，不是 workflow job。

## 真 CI 如果能做，会管什么

1. 每次 master 合并后，在目标设备型号上跑 terminal-emulator + terminal-view
   全部单测的真实 ART 结果；
2. 与基线比对测试数/失败数，任何回退阻断；
3. 产物留档（SUMMARY.json + 逐类日志 + DEX SHA）。

## 伪 CI 的本地仪式（替代上面三条）

触发时机（手动，不自动化）：
- 每次向 master 推 terminal-emulator/ 或 terminal-view/ 的改动后；
- 每次准备出新装机包前；
- 怀疑 JVM 单测与 ART 行为漂移时。

执行（当前在 rothko 上，~2 分钟）：

```sh
cd ~/fix/termux-beta-local-art
python3 tools/local-art-unit/run.py --module terminal-emulator \
  --out ~/.hermes/cache/scratch/art-unit-emu-$(date +%Y%m%dT%H%M%S)
python3 tools/local-art-unit/run.py --module terminal-view \
  --out ~/.hermes/cache/scratch/art-unit-view-$(date +%Y%m%dT%H%M%S)
```

验收判据（写死，不事后调整）：
- terminal-emulator：ok_classes=35，tests=235，failures=0（TerminalTestCase 基类
  的 FAILURES 不计）。
- terminal-view：ok_classes=11，tests=57，failures=0。
- 数字变了必须解释（新增测试 → 基线上调并写明提交；回退 → 阻断装机）。

证据归档：把两个 SUMMARY.json 复制到
~/termux-beta-local-art-evidence/<rev>-<日期>/art-unit/，与该提交的其他证据同目录。

## 明确不做

- 不写 .github/workflows 里的假 job——CI 跑不了就是跑不了；
- 不把本地全绿写成“设备验收完成”——这只是单测保真层；
- 不在这层测性能；性能走 local-art-render / local-art-fork-render。
