# glyph-atlas 候选腿 —— 已否决（证据留档）

结论：**否决**。不是“差不多但不能证”，是一致性门直接打回。

## 跑了什么

`--mode atlas`（run-20261103T140529Z）：基线 TerminalRenderer vs 隔离副本
TerminalRendererCand（drawTextRun 的字形调用换成 (codepoint,color,flags) 键的
位图缓存 + drawBitmap），48 帧 × full/mixed/full-attrs 三个负载，逐帧全图
`getPixels`+`Arrays.equals`。

## 门的结果

- full / mixed / full-attrs：48/48 帧全部 MISMATCH，首帧 24 万像素不同
  （first_pixel=13200，正好第 11 行起）。
- cjk 腿进程被杀（rc=-9），未能出数。
- 因此 CPU 腿从未执行——一致性都过不去，性能数没有意义。

## 根因（写进记录的，不是猜测）

atlas 实现按“每格一个字形、格点整数放置”放 tile，但基线在比例字体（Roboto）
下对每个 run 走 fontWidthMismatch 的 `canvas.save/scale` 重缩放分支，逐格放置
与整 run 重缩放根本不是同一种几何；像素门从第 11 行起大面积不同就是这个
原因，不是 AA 边缘。

## 留下的东西

- `candidate_atlas.py`（变换器 + no-AA 负控）与 run.py 的 atlas/atlascpu/
  atlasall 模式保留可用——将来若有人重提 glyph atlas，先回答重缩放分支再谈。
- 证据：tools/local-art-render/evidence/run-20261103T140529Z/（含
  atlas_TerminalRendererCand.java 副本与逐命令日志）。

## 对渲染线的最终判定

阶段分解 + 本次否决合起来：full-flood 的成本在 native 字形栅格
（draw_glyph 88.7%）且每个 run 的重缩放分支不可绕过；Java 层可行且等价的
改动面已经基本探完（行跳过/行复用/measure 缓存/paint 差分/atlas 否决）。
要再降刷屏成本，方向不在渲染器内部，而在**少产帧**（mailbox 合并、批量
位图上传）——那属于另一条线的评测。
