# TerminalRenderer bare-ART recording-cost harness

This harness measures CPU-side `TerminalRenderer.render()` cost on Android ART. It compiles the existing `terminal-view` and `terminal-emulator` Java classes, then runs the probe with `/system/bin/app_process64`; it does not install or start an app.

## Run

```sh
./terminal-view/renderer-art-perf/run.sh --preflight
./terminal-view/renderer-art-perf/run.sh
```

The default is 6 warmups and 24 timed repeats per scenario. To override them, set `RENDER_PERF_WARMUPS` (1–50) and `RENDER_PERF_REPEATS` (5–100). The runner compiles only `:terminal-view:compileDebugJavaWithJavac` and `:terminal-emulator:compileDebugJavaWithJavac`, offline, under a `flock` lock at the harness work root; `flock` waits for an existing holder. Each run gets a fresh receipt/work directory below `${TERMUX_TEST_WORK_ROOT:-${TMPDIR:-$HOME/.cache}/termux-harness/renderer-art-perf}/`.

The ART runtime JAR contains the compiled production modules and probe DEX. A separate canary DEX confirms app_process entered `main`; the runtime DEX and JAR are made read-only before launch. Receipts are read from files because app_process output can be swallowed. Runtime `ANDROID_DATA`/`dalvik-cache`, `TMPDIR`, and `java.io.tmpdir` are private to each run.

## Workloads and output

Each scenario builds two independent `TerminalEmulator` → `TerminalModelFrame` → `TerminalRenderFrame` inputs and alternates them. The alternating snapshots have distinct row identities, so each timed call records every visible row rather than measuring only a warm row-node cache hit. Both frames retain the same scenario content and projection. The harness asserts full row visitation and a complete 80×24 cell scan for every warmup and timed iteration.

Scenarios:

- `plain_ascii`: 80×24 plain ASCII text.
- `block_runs`: screen rows formed from runs of U+2580, U+2584, or U+2588, exercising the renderer's solid-block path and asserting that it stays a rect path (no glyph measurement, no WcWidth calls, no text runs, at most two rects per row).
- `block_cursor`: the same block rows with a visible block cursor; the cursor run must leave the rect fast path and still issue a text draw.
- `non_bmp`: supplementary-plane emoji rows; must exercise WcWidth, glyph measurement and text drawing.
- `wide_combining`: wide CJK cells plus combining marks; must exercise the non-ASCII width/combining path.
- `blank_and_space_rows`: 12 untouched blank-input rows plus 12 explicitly written space rows.
- `mixed_styles`: bold, underline, indexed foreground and background SGR styles; fixture styles are checked in the captured model.
- `selection_and_cursor`: visible block cursor plus a rectangular selection projection.

Every timed iteration emits a `RENDER_TIMING` line with `System.nanoTime()` wall time around the `TerminalRenderer.render()` call, a separate recording-envelope wall time around `beginRecording`/render/`endRecording`, and every `TerminalRenderStepMetrics` counter. Each scenario ends with `RENDER_SUMMARY` (`n`, min, median, p90); p90 uses nearest-rank ordering. `TerminalFrameDiagnostics` timing is enabled so `paintSetupNanos`, `drawRectNanos`, and `drawTextNanos` are populated as well as the call counters.

## Mechanism and measurement boundary

The probe initializes the Android system-font map using `Typeface.loadPreinstalledSystemFontMap` and creates the system `Typeface.MONOSPACE` `TerminalRenderer`. It bootstraps `ActivityThread.systemMain()` as the existing row-cache ART probe does. Every sample uses a real `RenderNode.beginRecording()` and Android `RecordingCanvas`, and checks that the canvas reports hardware acceleration. The timed region is only the production `TerminalRenderer.render()` method; the envelope also counts recording start and finish.

This measures Java/ART plus synchronous Android framework work needed to record a display list for the tested model and font. It does **not** submit the outer `RenderNode` through `HardwareRenderer`, replay it on RenderThread/GPU, read back pixels, or observe a window. It provides no evidence about GPU execution, HWUI submission, presentation, refresh rate, FPS, frame deadlines, or jank. A `RecordingCanvas` being hardware-accelerated describes the recording target, not GPU work. The results are single-device absolute measurements; they are not a performance comparison or an App-level frame-time claim.

The renderer's row-node cache is active for this real hardware `RecordingCanvas`; alternating distinct immutable model rows intentionally forces each row to be re-recorded on every measured call. The counters verify that mechanism. This is not a row-skip benchmark.

## Requirements and safety

- Android API 29+ with ART, `RenderNode`, `RecordingCanvas`, system fonts, and `/system/bin/app_process64`.
- `local.properties` with `sdk.dir` unless `ANDROID_SDK_ROOT`/`ANDROID_HOME` is set; Android SDK `android.jar`, D8 (or an SDK D8/R8 jar), JDK (`javac`, `java`, `jar`), Gradle wrapper, and `flock`.
- Current Termux UID; the runner does not call `su`, install packages, or use a network. No NDK is used.
- Optional tool/path overrides: `TERMUX_TEST_WORK_ROOT`, `ANDROID_SDK_ROOT`/`ANDROID_HOME`, `JAVAC`, `JAVA`, `JAR`, `D8`, `APP_PROCESS`, and `GRADLE_USER_HOME`.
- Sources and receipts for the harness stay in this directory; build receipts, logs, DEX and run artifacts live in the chosen temporary work root. No commit or push is performed.
