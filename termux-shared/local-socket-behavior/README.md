# Local socket native behavior probes

This directory makes the local-socket witnesses reproducible from the source revisions that introduced the fixes. It does not run Gradle or install, stop, or modify an app.

## What each proof checks

- **`readNative` ASan over-read** (`dd9773fc`): production `local-socket.cpp` plus the JNI-table fixture. RED must report a heap-buffer-overflow `WRITE of size 4`; GREEN must print `SURVIVED_OK`.
- **Blocked `accept()` syscall behavior** (`250c844e`): C probes compare close-only (accept remains blocked) with `shutdown(SHUT_RDWR)` (accept returns `EINVAL`) on this device.
- **Bare ART shutdown behavior** (`250c844e`): RED and GREEN production `liblocal-socket.so` variants run under `app_process64`. The probe verifies close-only leaves accept blocked, while shutdown wakes it and repeated accept exits with `EINVAL`.
- **Java/native path boundary** (`8ae6cd7c`): the exact source expressions are checked against this device's `sockaddr_un` boundary. RED has the sole mismatch at length 108; GREEN has none from 90–120.

## Run

```sh
./termux-shared/local-socket-behavior/run.sh --preflight
./termux-shared/local-socket-behavior/run.sh
```

The DEX is packaged in a read-only JAR. Before the host-side probes and ART arms, a tiny read-only DEX JAR must enter a canary `main` and write its receipt. Each ART arm writes its own receipt; the runner checks those files rather than trusting app_process stdout.

## Requirements

- Android/Termux on a compatible aarch64 device, current Termux UID, Python 3 and `timeout`; no Gradle task, package operation, `su`, or network access.
- `local.properties` with `sdk.dir` unless `ANDROID_SDK_ROOT` / `ANDROID_HOME` is set; SDK `android.jar`, D8, JDK (`JAVAC`, `JAVA`, `JAR`), and `APP_PROCESS`.
- Project-declared NDK (or `ANDROID_NDK_HOME` / `ANDROID_NDK_ROOT`) with `jni.h`; `CC`/`CXX` must target Android and provide the required ASan runtime.
- Overrides: `TERMUX_TEST_WORK_ROOT`, SDK/NDK variables above, `CC`, `CXX`, `JAVAC`, `JAVA`, `JAR`, `D8`, and `APP_PROCESS`. D8 candidates are tried newest-to-oldest until a valid DEX is emitted.
- Output defaults to `${TMPDIR:-$HOME/.cache}/termux-harness/local-socket-behavior/`; the canary, compiler logs, native receipts, ART receipts, and `proof-summary.txt` are kept there.

## Expected tail

```text
PASS | readNative ASan RED/GREEN | RED exit=134 ... WRITE of size 4 ...; GREEN exit=0 SURVIVED_OK
PASS | accept close/shutdown C probes | close: RESULT: accept STILL BLOCKED ...; shutdown: RESULT: ... errno=22 ...
PASS | bare ART real liblocal-socket.so RED/GREEN | RED ...; GREEN ...
PASS | Java/native path boundary RED/GREEN | RED ... len=108 ...; GREEN ... zero mismatches ...
LOCAL_SOCKET_BEHAVIOR_PASS
```

## Boundaries

The ASan fixture uses a mock `JNIEnv` and heap-backed array; the syscall probes cover the kernel behavior only. The ART arm runs the freshly built real native library under the current Termux UID with fixture Java classes; it is not the installed app and does not prove full Java service lifecycle, filesystem socket policy, or SELinux behavior.
