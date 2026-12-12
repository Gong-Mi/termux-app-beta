# TerminalSession real-ART PTY behavior probe

This probe exercises the checkout's real `TerminalSession`, `TerminalParserWorker`, and `TerminalEmulator` under Android's `/system/bin/app_process64`, using the module's real `libtermux.so` and `JNI.createSubprocess()`. The child is Android's `/system/bin/sh`; it is not an installed Termux app, bootstrap, emulator, or mock PTY.

This device-only probe builds just the arm64-v8a native task. It requires a single
Debug arm64 output in the checkout and rejects ambiguous CXX configurations;
it is not an all-ABI release build. Use an isolated tree when changing NDKs.

## What it verifies

- An empty per-run working directory and empty child environment (`String[0]`).
- The PTY master's live `/proc/self/fdinfo` flags contain `O_NONBLOCK`, with three PTMX descriptors while the session is live.
- Shell output crosses the production PTY reader, `ByteQueue`, `TerminalParserWorker`, and emulator; parser counters and screen cells agree.
- `ASCII_OK|中文` appears at the expected cells, including the two-column CJK character.
- A 350000-character CJK paste fits the parser budget but exceeds the outbound limit. The same shell must receive the next command; observe a warning and a main-thread rejection callback.
- A second private child triggers a deliberate PID callback fault after fork. Check the original exception, exit status, disappearance of the child, single completion, parser join and restored PTMX descriptor count. Duplicate/flag/worker launch faults are separate JVM tests.
- SGR foreground/inverse state and CSI cursor movement are decoded correctly.
- `exit 3` produces the real wait status and exactly one finish callback; `updateSize()` after completion is safe and does not change geometry.
- PTMX descriptors return to their pre-session baseline after cleanup.

## Run

```sh
./terminal-emulator/session-art-behavior/run.sh --preflight
./terminal-emulator/session-art-behavior/run.sh
./terminal-emulator/session-art-behavior/run.sh --negative-control
```

The runner invokes only the offline Gradle compilation tasks `:terminal-emulator:buildNdkBuildDebug[arm64-v8a]` and `:terminal-emulator:compileDebugJavaWithJavac`. It packages the DEX in a read-only JAR and makes the copied native library read-only. The intentional negative control omits the ASCII/CJK shell echo; the screen-text assertion must fail in the ART receipt, and the runner returns nonzero.

## Requirements

- Android/Termux on a device with the repository's compile SDK and a usable `app_process64`; run as the current Termux UID. No package operation, `su`, or download is used.
- `local.properties` with `sdk.dir` unless overridden by `ANDROID_SDK_ROOT` / `ANDROID_HOME`; the project-declared NDK under the SDK's `ndk/` directory unless `ANDROID_NDK_HOME` / `ANDROID_NDK_ROOT` overrides it.
- Termux JDK (`JAVAC`, `JAVA`, `JAR`), Gradle wrapper, `flock`, SDK `android.jar`, D8, and the cached `androidx.annotation:annotation:1.3.0` JAR under `GRADLE_USER_HOME` (default `$HOME/.gradle`).
- `TERMUX_TEST_WORK_ROOT`, `APP_PROCESS`, `D8`, `JAVAC`, `JAVA`, and `JAR` may be overridden. `CC`/`CXX` are available to related native harnesses. D8 falls through candidates until a valid DEX appears.
- Default output is `${TMPDIR:-$HOME/.cache}/termux-harness/session-art-behavior/`; the Gradle lock is `gradle.lock` inside that work root. Receipts include the canary and probe output, ART UID and isolated runtime paths.

## Expected successful tail

```text
PASS | PTY and nonblocking read path | ... O_NONBLOCK=true ...
PASS | oversize CJK rejected, subsequent input accepted | ...
PASS | PTY reader, parser worker, and emulator | ...
PASS | screen ASCII+CJK cell positions | ... 中 at column 9 width=2 ...
PASS | SGR foreground and inverse cell style | ...
PASS | CSI cursor movement | ...
PASS | exit status and finish callback | ... exit=3 ...
PASS | updateSize after session end | ... unchanged geometry=48x8->48x8
PASS | PTMX descriptor baseline | ... baseline_restored=true
PASS | startup rollback after native fork | ...
SESSION_ART_BEHAVIOR_PASS proofs=10 failures=0
```

The canary and probe each write a result receipt before the runner accepts a result. The ART subprocess uses an exclusive `ANDROID_DATA`/dalvik-cache, `TMPDIR`, and `java.io.tmpdir`, with `LD_PRELOAD` removed from its environment.

## Boundaries

This is a current-Termux-UID ART component contract, not an installed-app, foreground/UI, performance, or full security-sandbox test. It does not cover Activity/service lifecycle, rendering pixels, user interaction, or other shell programs.
