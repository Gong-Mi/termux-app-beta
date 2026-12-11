# Android ART am/local-socket behavior probe

This probe runs the real `termux-shared` Java socket and am-server classes in Android ART (`app_process64`) without installing an APK, using `su`, or contacting the network.

## What it verifies

1. The production `LocalSocketManager`, `LocalServerSocket`, JNI `liblocal-socket.so`, `LocalClientSocket`, and `AmSocketServer` handle an abstract AF_UNIX socket. A test-owned JNI peer sends the harmless `to-intent-uri -a android.intent.action.VIEW` request and reads the full NUL-delimited response through EOF; the production Java callback processes it.
2. A second client closes before the server writes its response. The production error callback runs, the listener remains alive, and a third request succeeds.
3. Socket descriptor targets return to the server-only count after each client and to the original count after server shutdown.

The DEX is packaged in a read-only JAR and all ART-loaded native libraries are read-only. A canary JAR must first write its `HARNESS_CANARY_MAIN_REACHED` marker to a receipt. The actual probe writes all result lines to `probe.receipt`; stdout is display-only.

## Run

```sh
./termux-shared/am-socket-art-behavior/run.sh --preflight
./termux-shared/am-socket-art-behavior/run.sh
```

The runner takes `gradle.lock` under its work root and invokes only the offline Java compilation task `:termux-shared:compileDebugJavaWithJavac`. It uses the existing arm64 `liblocal-socket.so` and cached `termux-am-library`, `hiddenapibypass`, and Guava inputs; it never fetches dependencies. It compiles only the test-owned abstract-socket connector outside Gradle.

## Requirements

- Android/Termux, current Termux UID, `app_process64`, and no package operations, `su`, or network access.
- `local.properties` with `sdk.dir` unless `ANDROID_SDK_ROOT` / `ANDROID_HOME` is set; the declared NDK (or `ANDROID_NDK_HOME` / `ANDROID_NDK_ROOT`) with `jni.h`; SDK `android.jar` and D8.
- Termux JDK (`JAVAC`, `JAVA`, `JAR`), `CC`, `unzip`, Gradle wrapper, `flock`, and offline caches under `GRADLE_USER_HOME` (default `$HOME/.gradle`) for `termux-am-library:2.0.0`, `hiddenapibypass:6.1`, and Guava `24.1-jre`.
- Existing generated `termux-shared` `R.jar` and arm64 `liblocal-socket.so` build outputs.
- Overrides: `TERMUX_TEST_WORK_ROOT`, SDK/NDK variables above, `CC`, `JAVAC`, `JAVA`, `JAR`, `D8`, `APP_PROCESS`, and `GRADLE_USER_HOME`.
- Output defaults to `${TMPDIR:-$HOME/.cache}/termux-harness/am-socket-art-behavior/`; the lock, compiled artifacts, canary receipt, probe receipt, and full logs remain there.

## Expected successful tail

```text
PASS | complete am response | exit_code=0 stdout="intent:\n" stderr="" bytes=11 eof=true
PASS | early-close write failure | callback returned; listener_alive=true; write_error="...Broken pipe..."
PASS | next client after early close | exit_code=0 stdout="intent:\n" bytes=11
PASS | socket descriptors return to baseline | baseline=... final=...
AM_SOCKET_ART_BEHAVIOR_PASS
AM_SOCKET_ART_RUN_PASS
```

The ART receipt records the effective UID, Android version and isolated runtime paths. The subprocess receives private `ANDROID_DATA`/dalvik-cache, `TMPDIR`, `java.io.tmpdir`, and no inherited `LD_PRELOAD`.

## Boundaries

`TermuxAmSocketServer.start(context)` is not called because it hardcodes a filesystem socket path. A minimal in-memory `Application` and test-owned JNI connector exercise the real server callback but do not establish framework `LocalSocket` interoperability, installed-app configuration, UI lifecycle, other `am` commands' permissions, or cross-UID policy.
