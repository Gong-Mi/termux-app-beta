# TerminalSession real-ART PTY behavior probe

This probe exercises the checkout's real `TerminalSession`, `TerminalParserWorker`, and `TerminalEmulator` under Android's `/system/bin/app_process64`, using the module's real `libtermux.so` and `JNI.createSubprocess()` PTY path. The child is Android's `/system/bin/sh`; it is not an installed Termux app, bootstrap, emulator, or mock PTY.

## What it verifies

- The shell is started in an empty per-run scratch working directory with an empty child environment (`String[0]`; the production JNI child path calls `clearenv()` before applying it).
- The PTY master's live `/proc/self/fdinfo` flags contain `O_NONBLOCK`. Three session-owned PTMX descriptors (master plus the reader/writer duplicates) appear while the session is live.
- Shell output crosses the production nonblocking PTY reader, `ByteQueue`, `TerminalParserWorker`, and emulator. Parser input/append/CSI/SGR counters and screen cells are checked together.
- `echo 'ASCII_OK|中文'` appears at the expected cells: ASCII at columns 0–8, `中` at column 9 with width 2, and `文` at column 11.
- SGR red is stored as foreground color index 1; the inverse SGR flag is present on the next cell.
- CSI cursor addressing and relative movement leave `C` at row 2, column 5 and the cursor at row 2, column 8 (zero-based).
- `exit 3` produces the real wait status 3 and exactly one `onSessionFinished` callback. Calling `updateSize()` after that callback does not throw or change the closed session's geometry.
- After callback/cleanup, the process's PTMX descriptor count returns to its pre-session baseline.

## Run

From the repository root or any other directory:

```sh
./terminal-emulator/session-art-behavior/run.sh
```

The runner invokes only these locked, offline Gradle compilation tasks:

```text
flock ~/.hermes/cache/scratch/gradle-b4.lock bash ./gradlew --offline --console=plain -PndkVersion=30.0.15729638 :terminal-emulator:externalNativeBuildDebug :terminal-emulator:compileDebugJavaWithJavac
```

It then compiles the Java probe, tries build-tools D8 candidates newest-to-oldest (requiring a real, valid `classes.dex`), packages the DEX in a read-only JAR for `app_process64`, and makes the copied native library read-only. All generated artifacts and the complete run log are kept under a new `~/.hermes/cache/scratch/sa-f/session-art-*/` directory. No Gradle test task is run. No package is installed, removed, or force-stopped; the runner does not use `su` or download anything.

### Negative control

```sh
./terminal-emulator/session-art-behavior/run.sh --negative-control
```

This deliberately omits the shell's expected ASCII/CJK `echo` command while keeping the rest of the PTY scenario intact. The screen-text assertion must print `FAIL | screen ASCII+CJK cell positions`, the Java probe must return nonzero, and `run.sh` itself must return nonzero. The control also continues through shell exit and cleanup so the remaining witnesses can be read.

## Expected successful tail

```text
PASS | PTY and nonblocking read path | ... O_NONBLOCK=true ... parser_input_bytes=...
PASS | screen ASCII+CJK cell positions | ... 中@9(width=2) 文@11
PASS | SGR foreground and inverse cell style | ... foreground=1 ... inverse=true
PASS | CSI cursor movement | ... C@row2,col5 cursor=row2,col8
PASS | exit status and finish callback | ... exit=3 callbacks=1
PASS | updateSize after session end | ... unchanged geometry=48x8
PASS | PTMX descriptor baseline | before=... live=... after=...
SESSION_ART_BEHAVIOR_PASS
ART_APP_PROCESS_EXIT=0
RUN_EXIT_CODE=0
```

The exact PTY count and parser counters are runtime-dependent; the expected checks and terminal marker are not.

## Boundaries

- This is a current-Termux-UID `app_process64` component contract, not the installed app, a foreground/UI test, a performance benchmark, or a full ART security sandbox.
- The terminal child is the real `/system/bin/sh`, but only the harness's fixed, local built-in/`stty` commands are sent. The environment is cleared; no network command or user data is used.
- PTY, parser, screen-model, callback, post-exit resize, and descriptor behavior are covered. App/service/activity lifecycle, rendering pixels, user interaction, and other shell programs are not.
- The PTMX live-count and `/proc/self/fdinfo` observations describe this process and this run only; they do not make claims about other processes or device-wide descriptors.
