# ART and host test harnesses

These runners are repository-local reproductions for an Android/Termux host. Each runner supports `--preflight`; run that before the full probe. The scripts do not install, remove, or force-stop packages, do not use `su`, and do not download dependencies.

## Coverage

| Harness | Evidence produced |
|---|---|
| `jni-behavior` | ART/JNI PTY creation, child output, window size, wait/exec status, and fd stability using the real `libtermux.so`. |
| `jni-fault-injection` | Host-side RED/GREEN C/JNI-table tests for `grantpt`, `unlockpt`, `ptsname_r`, and `fork` error cleanup. Its ART canary checks launcher startup only; the injected C fixture itself is not an ART test. |
| `session-art-behavior` | The production `TerminalSession` → PTY → parser worker → emulator behavior, screen/cursor/style results, exit callback, and PTMX cleanup under ART. |
| `local-socket-behavior` | Host ASan and syscall facts, a Java/native pathname boundary comparison, and RED/GREEN production native `accept()` behavior under ART. |
| `am-socket-art-behavior` | Production `termux-shared` Java am/socket response, early peer-close recovery, subsequent client handling, and socket-fd cleanup under ART. |
| `row-cache-art-behavior` | `TerminalRenderer` row-cache decisions and real `RenderNode` display-list presence under ART, including viewport-scroll cache shifting, positive system-font width/line-height checks, and per-render recording time. |
| `renderer-art-perf` | CPU-side `TerminalRenderer.render()` display-list recording time with real `RenderNode`/`RecordingCanvas` across ASCII, block, block-cursor, non-BMP, wide/combining, blank, mixed-style, and selection/cursor workloads; no GPU, presentation, FPS, or jank claim. |

## New-device procedure

Clone/check out the repository on the Android/Termux device, ensure its required local SDK/NDK and offline Gradle/dependency inputs are present, then run from the repository root. To keep all outputs together, select one work root (or leave the variable unset for per-harness defaults):

```sh
export TERMUX_TEST_WORK_ROOT="${TMPDIR:-$HOME/.cache}/termux-harness"

for runner in \
  terminal-emulator/jni-behavior/run.sh \
  terminal-emulator/jni-fault-injection/run.sh \
  terminal-emulator/session-art-behavior/run.sh \
  termux-shared/local-socket-behavior/run.sh \
  termux-shared/am-socket-art-behavior/run.sh \
  terminal-view/row-cache-art-behavior/run.sh \
  terminal-view/renderer-art-perf/run.sh
do
  "$runner" --preflight || exit $?
  "$runner" || exit $?
done
```

Preflight reports each prerequisite name, resolved path, and `OK`/`MISSING`, plus Android release/API and the current host UID. It must return zero before the runner builds or starts its probe. None of these harnesses uses `perf_event_paranoid`.

`TERMUX_TEST_WORK_ROOT` is the work root when set; each run creates a unique harness-prefixed subdirectory. If it is unset, the default is `${TMPDIR:-$HOME/.cache}/termux-harness/<harness-name>/`. Runs that invoke Gradle keep `gradle.lock` in that root and use only the explicitly documented offline compile tasks. Receipts, logs, class files, DEX/JARs, and native outputs stay in each run directory.

## Tool discovery and overrides

- SDK selection: `ANDROID_SDK_ROOT`, then `ANDROID_HOME`, then `sdk.dir` in repository-root `local.properties`. `ANDROID_JAR` may override the selected compile-platform JAR.
- NDK selection: `ANDROID_NDK_HOME` / `ANDROID_NDK_ROOT` override discovery. Otherwise use `<sdk.dir>/ndk/<ndkVersion>` declared by the project when installed, then another installed NDK under `<sdk.dir>/ndk/`.
- Tool overrides: `CC`, `CXX`, `JAVAC`, `JAVA`, `JAR`, `D8`, `APP_PROCESS`, `PYTHON`, `TIMEOUT`, and, where relevant, `GRADLE_USER_HOME` and `UNZIP`. The Termux prefix is derived from `PREFIX` or the discovered Termux tool path.
- D8 is tried newest-to-oldest, with an explicit `D8` override first. A candidate is accepted only if it exits successfully and emits a valid non-empty DEX. A silent D8 (including affected 36.0.0 wrappers) is skipped in favor of the next candidate.
- Every ART runner first starts a tiny DEX-in-JAR canary using the same app_process launch helper as the real probe. The canary must write `HARNESS_CANARY_MAIN_REACHED` to its file receipt; otherwise the failure is reported as an ART startup problem. Real probe result lines are also tee'd to run-directory receipts, which are authoritative when app_process stdout is absent.
- Each ART child gets a per-run `ANDROID_DATA`/dalvik-cache, `TMPDIR`, and `java.io.tmpdir`; `LD_PRELOAD` is removed. DEX JARs and loaded `.so` files are read-only. Receipts record Android version, UID, and runtime environment; the row-cache receipt additionally records font width and line height.

## Evidence boundary and source of the rules

The canary/receipt, JAR classpath, read-only ART input, and isolated runtime-directory rules are based on ART-harness experience from the Momo reverse-engineering line. They distinguish “app_process entered `main` and emitted a receipt” from a probe that never started, and they prevent a swallowed stdout stream from being mistaken for a test result.

The strongest ART-only conclusions here concern actual ART class loading, framework/font/`RenderNode` behavior, and execution of the selected JNI/native code under the recorded Android version and UID. The host-side ASan and C syscall fixtures are narrower host/kernel evidence; they do not become ART evidence just because their runner also checks a canary. None of these harnesses proves installed-app lifecycle, UI presentation, SELinux policy, or system-wide security behavior.

Not installing packages, running as an ordinary UID, and isolating directories are **state isolation only, not a permission/security sandbox**. The child retains the permissions of its UID; the harnesses make no stronger security claim.
