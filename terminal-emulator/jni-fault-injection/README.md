# JNI PTY error-path fault injection

This host-side probe verifies the `close(ptm)` fixes in `create_subprocess` without Gradle, an installed app, package operations, root, or network access. `run.sh` extracts the production helper and `create_subprocess` bodies from the selected Git revisions with `git show`, compiles them into a small JNI-table fixture, and runs each injected error path against RED and GREEN.

## What each proof checks

- `grantpt` failure: the error short-circuit must not proceed to `unlockpt`, `ptsname_r`, or `fork`.
- `unlockpt` failure: `ptsname_r` and `fork` must not be called.
- `ptsname_r` failure.
- `fork` failure after successful `grantpt`, `unlockpt`, and `ptsname_r` stubs.

For each path, the fixture opens a real `/dev/ptmx` descriptor, substitutes the selected system call with a deterministic failure, and intercepts production `close()` calls. It then checks both whether that exact descriptor remains valid (`fcntl(F_GETFD)`) and how many production closes were observed. The RED source defaults to `2cabd33f`; GREEN defaults to `4df66f70`.

## Run

```sh
./terminal-emulator/jni-fault-injection/run.sh
```

Or, from this directory:

```sh
./run.sh
```

The runner uses `$PREFIX/bin/clang` with target `aarch64-unknown-linux-android36`, discovers the existing NDK `jni.h` and Clang ASan runtime, and runs with `ASAN_OPTIONS='abort_on_error=1:detect_leaks=0'`. It makes no downloads and does not invoke Gradle. All extracted sources, compiler outputs, logs, and proof summaries are stored in a unique directory under `~/.hermes/cache/scratch/sa-c/`.

To exercise the negative control, make the RED input point at the fixed source. The same proof must become `FAIL`, and `run.sh` must return nonzero:

```sh
set +e
RED_REF=4df66f70 ./terminal-emulator/jni-fault-injection/run.sh
rc=$?
set -e
test "$rc" -ne 0
```

## Expected output tail

A successful run ends with four proof lines and the pass marker (fd numbers are runtime-dependent):

```text
PASS | grantpt failure | RED: injected grantpt failure leaves ptm open (leak); GREEN: production close(ptm) ran and the fd is closed
PASS | unlockpt failure | RED: injected unlockpt failure leaves ptm open (leak); GREEN: production close(ptm) ran and the fd is closed
PASS | ptsname_r failure | RED: injected ptsname_r failure leaves ptm open (leak); GREEN: production close(ptm) ran and the fd is closed
PASS | fork failure | RED: injected fork failure leaves ptm open (leak); GREEN: production close(ptm) ran and the fd is closed
JNI_FAULT_INJECTION_PASS
```

The individual witness values (`ptm_open`, `close_calls`, the injected-call counters, and JNI throw-stub calls) are included on each proof line and in the per-run files. Any build, setup, fixture, or behavioral failure makes the runner exit nonzero.

## Boundaries

- This is a host-side harness calling the extracted production C functions with a minimal stub `JNIEnv` table and substitute system calls. It is not the installed app process, ART, or an Android instrumentation test.
- The harness does open a real host `/dev/ptmx` descriptor, but it does not call the real `grantpt`, `unlockpt`, `ptsname_r`, or `fork`; their success/failure behavior is supplied by deterministic stubs. The child branch and successful subprocess lifecycle are not exercised.
- It verifies descriptor ownership on the four early-error paths only. It does not cover failures in `open`, `tcgetattr`, `tcsetattr`, `ioctl`, child-side `open`, `exec`, Java-side JNI string/array handling, or app lifecycle.
- ASan checks the harness execution environment, not the descriptor leak itself; the leak oracle is the observed production `close()` call plus `fcntl(F_GETFD)` on the exact ptm descriptor.
