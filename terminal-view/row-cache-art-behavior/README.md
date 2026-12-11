# Terminal row-cache ART behavior probe

This probe checks `TerminalRowNodeCache` invalidation and reuse on the device's Android ART runtime. It compiles the existing `terminal-view` and `terminal-emulator` Java classes, then runs a same-package probe through `/system/bin/app_process64` without installing an app or using `su`.

## What it verifies

- A first render records every visible row into real `RenderNode`s.
- A stable row object with unchanged cursor/selection projection reuses its previous display list.
- A changed row identity records only that row; cursor and selection projection changes record only the affected rows.
- Row-count, canvas-width, column-count, reverse-video, cursor-style, cursor-color, and palette changes force a full visible-row recording.
- The probe reflects the cache's row/node/projection arrays and requires `RenderNode.hasDisplayList()` for the outer node and every visible row node. No counters are added to production classes; visited/skipped evidence comes from the existing `TerminalRenderer` step metrics.

Frames are produced by real `TerminalEmulator`/`TerminalBuffer` state and `TerminalModelFrame` snapshots, including the dirty-row journal for row-identity reuse. Rendering goes through `TerminalRenderer.render()` using the `RecordingCanvas` returned by a real `RenderNode.beginRecording()`.

## Run

From the repository root:

```sh
./terminal-view/row-cache-art-behavior/run.sh
```

The runner acquires `~/.hermes/cache/scratch/gradle-b4.lock` and runs only the offline Java compile tasks `:terminal-view:compileDebugJavaWithJavac` and `:terminal-emulator:compileDebugJavaWithJavac`. It then tries SDK build-tools `d8` candidates newest-first, accepting only a non-empty DEX with a valid header and file-size field. The DEX and runtime JAR are made read-only before ART loads them.

The normal run also executes the negative control: it keeps the palette unchanged but runs the assertion that a changed palette must force a full redraw. The assertion must fail inside the child ART process, and the runner verifies the assertion witness and nonzero child exit before returning success.

To run only that intentionally failing control, use:

```sh
./terminal-view/row-cache-art-behavior/run.sh --negative-control
```

This mode is expected to exit nonzero (currently 23) and print `NEGATIVE_CONTROL_ASSERTION_CAUGHT | paletteEqual=true`. An exit of zero is a failed negative-control gate.

Build logs, DEX/JAR artifacts, raw ART output, receipt, and SHA-256 list are retained in a fresh directory below `~/.hermes/cache/scratch/sa-h/`. The script clears `LD_PRELOAD` and `LD_LIBRARY_PATH` only for the `app_process64` child and keeps its HOME, TMPDIR, and Android data/cache paths in that run directory.

## Expected output tail

A successful normal run ends with lines of this form (counts are for the fixed 4-row/5-row scenarios):

```text
PASS | display-list witness | real outer RenderNode and every visible row RenderNode report hasDisplayList=true
TERMINAL_ROW_NODE_CACHE_ART_PASS
RUNTIME=Android 17 sdk=37 uid=... backend=RenderNode.beginRecording/RecordingCanvas
NEGATIVE_CONTROL_ASSERTION_CAUGHT | paletteEqual=true | palette change must force full re-record: expected full row recording ... observed visited=0 skipped=4 ...
PASS | negative control | unchanged palette triggered the intentionally false full-redraw assertion; child exit=23
TERMINAL_ROW_NODE_CACHE_ART_PASS
ART_RECEIPT=.../receipt.txt
ART_SHA256SUMS=.../SHA256SUMS
```

The standalone `--negative-control` mode instead ends with `NEGATIVE_CONTROL_INTENTIONAL_NONZERO_EXIT=23` and process exit status 23.

## Boundaries

- This validates cache decisions and Android display-list recording only. It does not compare pixels, submit a `HardwareRenderer` frame, measure GPU performance, or prove presentation to a window/display.
- The probe uses a real system `Context`, system fonts, ART, `RenderNode`, and the production `TerminalRenderer`; it is not a launched `TerminalView`/Activity and does not cover Window, ViewRoot, Choreographer, focus, IME, or lifecycle behavior.
- It does not test the installed Termux package, production parser-worker scheduling, or PTY/JNI behavior. Emulator input is synthetic ANSI data fed to the real emulator implementation.
- No package is installed, removed, or force-stopped; no `su` is invoked; the runner performs no download and runs no test task.
