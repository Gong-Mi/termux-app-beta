# 离屏 HardwareRenderer / GPU 像素读回合同

    python tools/local-art-gpu/run.py --out /绝对路径/全新目录

真实生产 `TerminalRenderer` → 硬件 `RecordingCanvas` / `RenderNode` → `HardwareRenderer` → `ImageReader.Surface` → 像素读回。不创建 Activity/ViewRootImpl/SurfaceControl，不显示到屏幕，不安装或接入现有 com.termux，不 root。

源码固定为 `0b5e92864888b5c960b013d6a72bf48b7353d157`，编译后 DEX 0444。每次在独占 build/cache/tmp 下运行，保留 ambient 环境但清除 preload/library path；不会清理已有构建或覆盖旧证据。生产源码与 harness 各自冻结并记 SHA。

严格核对20个具名门的完整有序名单，缺门、重名、非零 rc、无 runtime 或无最终 RESULT/GATES 都不能通过。覆盖：

- 硬件 Canvas、实际生产 renderer 的工作计数、ImageReader 可得图像。
- 相同帧重复绘制逐像素一致；持有上一张 Image 时绘制下一帧，旧图逐像素不变。
- selection/cursor 的像素变化局限在其允许投影区域。
- 80×24→100×30尺寸变化、surface替换、新 reader 得帧、旧 reader关闭不伤新目标。
- 非对齐宽度的 rowStride/pixelStride 解码，拒绝错误地按紧密行读取。
- 空帧与无绘制负控。
- 额外的真实生产字形标记：统一黑背景、白色文本、隐藏光标。随机真彩背景本身也能产生大量“ink”，所以不能用它单独证明字形。标记只接受有结构的前景、拒绝空白/整块填充/越行泄漏；oracle 在程序内有正负自测。

本机父级实跑：同一 contract PID 中出现 RenderThread/HWUI 和 `/dev/mali0` 映射，硬件 Canvas 为 true，20门PASS。独立GL身份先导回报Mali-G720；不要把另一个PID的GL字符串当作该contract具体GLES/Vulkan backend的证明。

证据边界：是真实离屏硬件绘制与GPU读回，不是屏幕present/vsync、Activity合成或输入延迟；不是持续负载或性能结论；通过有限图像合同不证明race-free。当前生产负载以ASCII/真彩为主，未认证全部CJK/组合字/全部终端协议。
