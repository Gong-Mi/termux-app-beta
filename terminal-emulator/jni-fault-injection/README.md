# JNI PTY error-path fault injection

This host-side probe verifies the `close(ptm)` fixes in `create_subprocess` without Gradle, an installed app, package operations, root, or network access. It extracts production helpers from the selected local Git revisions with `git show`, compiles a JNI-table fixture, and runs each injected error path against RED and GREEN.

## What each proof checks

- `grantpt` failure: later `unlockpt`, `ptsname_r`, and `fork` calls do not run.
- `unlockpt` failure: `ptsname_r` and `fork` do not run.
- `ptsname_r` failure.
- `fork` failure after the successful setup stubs.

For each path, the fixture opens a real `/dev/ptmx`, substitutes the selected call with a deterministic failure, and intercepts production `close()` calls. It checks whether that exact descriptor remains valid and how many production closes were observed. The RED source defaults to `2cabd33f` (known leaking baseline); GREEN defaults to `HEAD`, so every run checks the candidate itself. Override with `RED_REF` / `GREEN_REF`.

## Run

```sh
./terminal-emulator/jni-fault-injection/run.sh --preflight
./terminal-emulator/jni-fault-injection/run.sh
```

The proof itself uses Termux Clang for target `aarch64-unknown-linux-android<compileSdkVersion>`, the NDK JNI header, the matching Clang ASan runtime, Python 3 and `timeout`. Before the C fixture runs, a tiny read-only DEX JAR is launched through the selected `APP_PROCESS`; its receipt must prove that Java `main` was entered. This canary is a startup check, not part of the host-side JNI proof.

## Requirements

- Android/Termux, current Termux UID, repository local Git objects for `RED_REF` and `GREEN_REF`; no fetch is performed.
- `local.properties` with `sdk.dir` unless overridden by `ANDROID_SDK_ROOT` / `ANDROID_HOME`; installed platform `android.jar`, Java (`JAVAC`, `JAVA`, `JAR`), a real D8 candidate, and `APP_PROCESS`.
- The project-declared NDK (or `ANDROID_NDK_HOME` / `ANDROID_NDK_ROOT`) with `jni.h`; `CC` must provide the matching ASan runtime. `PYTHON` and `TIMEOUT` can override their command paths.
- `TERMUX_TEST_WORK_ROOT` selects the output root. Otherwise output is under `${TMPDIR:-$HOME/.cache}/termux-harness/jni-fault-injection/`. No Gradle lock is needed because this harness invokes no Gradle task.

## Expected successful tail

```text
PASS | grantpt failure | RED: ... ptm_open=1 ...; GREEN: ... ptm_open=0 ...
PASS | unlockpt failure | RED: ...; GREEN: ...
PASS | ptsname_r failure | RED: ...; GREEN: ...
PASS | fork failure | RED: ...; GREEN: ...
JNI_FAULT_INJECTION_PASS
```

The individual `WITNESS` values are preserved in per-arm logs and `proof-summary.txt`, which records the run UID. A failed proof or missing receipt makes the runner exit nonzero.

## Boundaries

- This is a host-side harness calling extracted production C functions with a minimal stub `JNIEnv` table. The canary alone runs under ART; the injected C cases do not.
- The fixture opens a real PTY descriptor but supplies deterministic stubs for the injected calls. It does not validate the successful child lifecycle or other failures such as `open`, `ioctl`, or Java-side JNI handling.
- ASan checks the host execution environment. The descriptor-leak oracle is the observed production `close()` plus `fcntl(F_GETFD)` on the exact descriptor.
