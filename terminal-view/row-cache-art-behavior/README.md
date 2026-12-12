# Terminal row-cache ART behavior probe

This probe checks `TerminalRowNodeCache` invalidation and reuse on Android ART. It compiles the existing `terminal-view` and `terminal-emulator` Java classes and runs a same-package probe through `/system/bin/app_process64` without installing an app or using `su`.

## What it verifies

- A first render records each visible row into real `RenderNode`s; unchanged row identity/projection reuses the display list.
- A viewport scroll shifts the per-index row cache, so only the newly exposed row is recorded while the other visible rows replay their display lists; multi-row scroll and a non-contiguous jump (full cache clear) are covered too.
- Shrinking the visible row count clears retained row and RenderNode entries beyond the new count.
- A changed row identity and cursor/selection projections record only affected rows.
- Selection projection survives a viewport shift, records only its rows when created or cleared, and does not invalidate unselected rows.
- Row count, canvas width, columns, reverse video, cursor style, palette, and cursor-color changes force a full visible-row recording.
- Reflected cache state and `RenderNode.hasDisplayList()` agree with the actual render results.
- The system-font map is initialized before the renderer; `TerminalRenderer` character width and line height must both be positive and are recorded in the ART receipt.
- Each render scenario emits a `RENDER_TIMING` receipt line with `render_ms`, `visitedRows`, `skippedRows`, and `displayLists`.

Frames come from real `TerminalEmulator`/`TerminalBuffer` state and `TerminalModelFrame` snapshots. Rendering uses the `RecordingCanvas` returned by a real `RenderNode.beginRecording()`.

`render_ms` is elapsed `System.nanoTime()` time around the synchronous `TerminalRenderer.render()` call while recording to the `RecordingCanvas`. This is CPU-side RenderNode display-list recording time; the timer stops before `RenderNode.endRecording()` and cache/evidence inspection. It is not a thread-CPU counter.

## Run

```sh
./terminal-view/row-cache-art-behavior/run.sh --preflight
./terminal-view/row-cache-art-behavior/run.sh
./terminal-view/row-cache-art-behavior/run.sh --negative-control
```

The runner uses only offline Java compile tasks `:terminal-view:compileDebugJavaWithJavac` and `:terminal-emulator:compileDebugJavaWithJavac`, protected by the work-root `gradle.lock`. The normal run also executes a negative control: with an unchanged palette, an intentionally false “palette changed” assertion must fail inside the ART child and be recorded. Standalone `--negative-control` returns nonzero by design.

## Requirements

- Android/Termux with ART, `RenderNode`, system fonts and `app_process64`; the system font initializer `Typeface.loadPreinstalledSystemFontMap` must be available. The cache-recording API requires a modern Android platform (API 29+).
- `local.properties` with `sdk.dir` unless `ANDROID_SDK_ROOT` / `ANDROID_HOME` is set; SDK `android.jar`, D8, JDK (`JAVAC`, `JAVA`, `JAR`), Gradle wrapper, and `flock`.
- Current Termux UID; no package operation, `su`, or network access. No NDK is required by this Java-only harness.
- Overrides: `TERMUX_TEST_WORK_ROOT`, `ANDROID_SDK_ROOT` / `ANDROID_HOME`, `JAVAC`, `JAVA`, `JAR`, `D8`, `APP_PROCESS`, and `GRADLE_USER_HOME`.
- Output defaults to `${TMPDIR:-$HOME/.cache}/termux-harness/row-cache-art-behavior/`; DEX JAR, canary/probe receipts, Gradle logs and hashes are kept there.

## Expected successful tail

```text
PASS | renderer font metrics | char_width=... line_height=...
PASS | display-list witness | real outer RenderNode and every visible row RenderNode report hasDisplayList=true
TERMINAL_ROW_NODE_CACHE_ART_PASS
PASS | negative control | unchanged palette triggered the intentionally false full-redraw assertion; child exit=23
TERMINAL_ROW_NODE_CACHE_ART_PASS
```

The runner judges the file receipts, not app_process stdout. Each child uses a private `ANDROID_DATA`/dalvik-cache, `TMPDIR`, and `java.io.tmpdir`; `LD_PRELOAD` is removed, and the receipt records UID and font metrics.

## Boundaries

This validates cache decisions and Android display-list recording. It does not compare pixels, submit a `HardwareRenderer` frame, measure GPU performance, or prove presentation to a window. The per-scenario `render_ms` is not GPU/HWUI submission time, presentation time, FPS, or jank. It is not a launched Activity/`TerminalView` and does not cover Window, ViewRoot, Choreographer, focus, IME, or lifecycle behavior.
