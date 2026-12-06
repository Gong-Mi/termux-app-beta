# Java ↔ native PTY boundary behavior probe

Runs on the device (app_process + the real `libtermux.so`) and exercises the JNI surface
that cannot be covered by JVM unit tests:

- `JNI.createSubprocess` with different `cwd` strings returns a live pty master and the
  child actually runs (`GetStringUTFChars` / `ReleaseStringUTFChars` path).
- `JNI.setPtyWindowSize` is visible to the child (`stty size` reports `30 100`).
- `Os.read` / `Os.poll` over the master fd receive the child output.
- `JNI.waitFor` reaps the child and reports its real status.
- A failing `exec` reports a non-zero status (it is not swallowed as success).
- 10 create/close cycles do not grow `/proc/self/fd` (no ptm/fd leak).

## Run

    ./terminal-emulator/jni-behavior/run.sh
    CHECKJNI=1 ./terminal-emulator/jni-behavior/run.sh

`CHECKJNI=1` sets `debug.checkjni=1` for the run (needs root). The pre-fix
`ReleaseStringUTFChars(env, cmd, cmd_cwd)` bug would abort under CheckJNI; the fixed code
passes the same run.

Expected tail:

    PASS fd leak: before=76 after=76
    JNI_BEHAVIOR_PASS

## Boundaries

- This is a behavior probe, not instrumentation: it runs under `app_process` as root/shell,
  not inside the app process. It proves the JNI contract the app relies on, not app-level
  lifecycle or SELinux policy.
- It does not inject `grantpt`/`fork` failures, so the two error-path `close(ptm)` fixes are
  compile-verified only; the exec-failure path is covered.
- The pty target is `/system/bin/sh`; a real Termux bootstrap shell is not required.