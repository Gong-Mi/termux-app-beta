# Java ↔ native PTY boundary behavior probe

Runs on Android ART with `app_process` and the real `libtermux.so`. It exercises the JNI surface that cannot be covered by JVM unit tests:

- `JNI.createSubprocess` returns a live PTY master and launches `/system/bin/sh`.
- `JNI.setPtyWindowSize` is visible to the child (`stty size` reports `30 100`).
- `Os.read` / `Os.poll` over the master fd receive child output.
- `JNI.waitFor` reaps the child and reports its real status.
- A failing `exec` reports a non-zero status.
- Ten create/close cycles do not grow `/proc/self/fd`.

## Run

```sh
./terminal-emulator/jni-behavior/run.sh --preflight
./terminal-emulator/jni-behavior/run.sh
```

`--preflight` prints each required path and its `OK`/`MISSING` status, plus the Android release/API and UID. It does not build. The device run uses only the offline Gradle tasks `:terminal-emulator:buildNdkBuildDebug[arm64-v8a]` and `:terminal-emulator:compileDebugJavaWithJavac`, protected by the work-root `gradle.lock`. It also tests the pre-fork rejection of an empty PID slot and null entries in argv or envp.

## Requirements

- Android/Termux on a device supported by the repository's compile SDK; run as the current Termux UID. No `su`, package operation, or network access is used.
- Repository `local.properties` with `sdk.dir`, unless `ANDROID_SDK_ROOT` or `ANDROID_HOME` is set.
- The project-declared NDK version installed under `<sdk.dir>/ndk/`; `ANDROID_NDK_HOME` or `ANDROID_NDK_ROOT` can select another installed NDK.
- Termux `javac`, `java`, `jar`, Gradle wrapper and `flock`; SDK platform `android.jar`, build-tools D8, and `/system/bin/app_process64`.
- Environment overrides: `TERMUX_TEST_WORK_ROOT`, `ANDROID_SDK_ROOT` / `ANDROID_HOME`, `ANDROID_NDK_HOME` / `ANDROID_NDK_ROOT`, `JAVAC`, `JAVA`, `JAR`, `D8`, and `APP_PROCESS`. `PREFIX` may select the Termux tool prefix. D8 candidates are tried newest-to-oldest and accepted only when they emit a valid DEX; a silent D8 does not stop fallback.
- By default outputs are under `${TMPDIR:-$HOME/.cache}/termux-harness/jni-behavior/`. Setting `TERMUX_TEST_WORK_ROOT` uses that directory as the work root. The run keeps its JAR/DEX, read-only native library, canary receipt, probe receipt, Gradle log and run log there.

## Expected witnesses

```text
PASS fd leak: before=... after=...
JNI_BEHAVIOR_PASS
```

Every probe result is tee'd to `probe.receipt`; `run.sh` judges that receipt, not app_process stdout. A tiny read-only DEX-in-JAR canary must first write `HARNESS_CANARY_MAIN_REACHED` to its receipt. The ART child receives a private `ANDROID_DATA`/dalvik-cache, `TMPDIR` and `java.io.tmpdir`; it does not inherit `LD_PRELOAD`. The receipt records the actual ART UID.

## Boundaries

- This proves the JNI contract exercised in an `app_process` component run as the current Termux UID, not the installed app's lifecycle, SELinux policy, or foreground behavior.
- It does not inject `grantpt`/`fork` failures; those error paths are compile-verified here and behavior-tested by `jni-fault-injection`.
- The PTY child is `/system/bin/sh`; no Termux bootstrap shell is required.
