# Local socket native behavior probes

This directory makes the four local-socket witnesses reproducible from the source revisions that introduced the fixes. It follows the small device-probe pattern used by `terminal-emulator/jni-behavior/`, but it does not run Gradle or install, stop, or modify an app.

The runner extracts RED from each fix's parent and GREEN from the fix commit with `git show`, stages those sources only under the per-run receipt directory, then builds and executes the probes.

## What each proof checks

- **`readNative` ASan over-read** (`dd9773fc`): builds the real `local-socket.cpp` entry point with the JNI-table fixture in `src/read_native_fixture.cpp`. The first pipe read returns one byte; the next supplies four. RED asks `read()` for the original four-byte length again and must report an ASan heap-buffer-overflow `WRITE of size 4` in `Java_com_termux_shared_net_socket_local_LocalSocketManager_readNative`. GREEN must exit normally and print `SURVIVED_OK`.
- **Blocked `accept()` syscall behavior** (`250c844e`): the two C probes compare closing a listening descriptor with `shutdown(SHUT_RDWR)` on this device's Bionic/Linux kernel. They use abstract UNIX sockets, so neither probe creates a socket file. RED expects close-only to leave `accept()` blocked; GREEN expects shutdown to wake it with `EINVAL`.
- **Bare ART shutdown behavior** (`250c844e`): compiles RED and GREEN `local-socket.cpp` into fresh `liblocal-socket.so` files, dexes a small Java harness, and runs each under `/system/bin/app_process64`. RED closes only and expects the native accept thread to remain blocked. GREEN calls the production JNI `shutdownSocketNative`, checks that blocked `acceptNative` returns `retval=-1 errno=22`, and checks that a repeated accept exits with the same errno.
- **Java/native path boundary** (`8ae6cd7c`): extracts the exact `LocalServerSocket.java` reject expression and native C++ boundary from the RED/GREEN commits. It compiles a Java differential harness with that expression, and a C probe that computes the device's `sockaddr_un` effective limit. RED must show the sole mismatch at length 108; GREEN must show zero mismatches for lengths 90 through 120.

## Run

From any directory in the checkout:

```sh
./termux-shared/local-socket-behavior/run.sh
```

The script discovers the Termux Clang, NDK `jni.h`, SDK `android.jar`, `d8`, and bare ART executable. It is intended to run on an Android/Termux aarch64 host. The DEX and compiled native libraries are made read-only before `app_process64` loads them, as required by ART's writable-code protections. It sets `TMPDIR`, `HOME`, Java cache, dex cache, native build outputs, and logs inside a new directory under:

```text
~/.hermes/cache/scratch/local-socket-port/run-XXXXXXXX/
```

The final output includes `RECEIPT_DIR=...`, four `PASS | ...` or `FAIL | ...` lines with their witness text, and `LOCAL_SOCKET_BEHAVIOR_PASS` on success. Full build/run logs, extracted RED/GREEN production sources, compiled binaries/libraries, generated Java source, DEX, and `proof-summary.txt` remain in that receipt directory. A failing proof makes the script exit nonzero; no generated file is written to this repository.

The native fixtures need the NDK's `jni.h`/`jni_md.h`; these SDK headers are not copied here. The small `android/log.h` compile stub is included in `src/stubinc/android/log.h`. No Gradle build, `su`, package operation, or installed-app interaction is used.

## Expected tail

A successful run ends with lines of this form (the ASan address and source line are runtime-dependent):

```text
PASS | readNative ASan RED/GREEN | RED exit=134 ... heap-buffer-overflow ... WRITE of size 4 ...; GREEN exit=0 SURVIVED_OK
PASS | accept close/shutdown C probes | close: RESULT: accept STILL BLOCKED after close(); shutdown: RESULT: accept returned ret=-1 errno=22 after shutdown()
PASS | bare ART real liblocal-socket.so RED/GREEN | RED exit=0 ART_RED_WITNESS: accept STILL BLOCKED after close-only; GREEN exit=0 ART_GREEN_WITNESS: shutdown woke accept with EINVAL; repeated accept also exits
PASS | Java/native path boundary RED/GREEN | RED ... OLD-MISMATCH len=108 ...; GREEN ... new mismatches vs native: 0 ...
LOCAL_SOCKET_BEHAVIOR_PASS
```

## Boundaries

- The ASan fixture calls the production native `readNative` function, but supplies a small mock `JNIEnv` table and a heap-backed byte-array stand-in. It does not validate ART's real array pin/release behavior or the production Java read wrapper.
- The C accept probes establish kernel syscall wake behavior only. They do not test Java listener ownership, callback behavior, peer credentials, or the full `LocalServerSocket` service lifecycle.
- The ART probe runs the freshly built production native library under the current Termux UID, with minimal Java ABI fixtures using the production JNI class names and `JniResult` constructor. It is not the installed app, does not compile or execute the full production `LocalSocketManager`/`LocalServerSocket` Java classes, and does not prove app lifecycle or SELinux policy.
- The path differential compiles the exact gate expression extracted from the selected Java revision and verifies the native boundary formula against this device's `sockaddr_un` sizes. It does not call `LocalServerSocket.start()`, exercise canonicalization or directory-creation side effects, test multibyte UTF-8 path cases, or prove filesystem namespace policy.
- It does not cover the separate `0b3f29a2` `LocalClientSocket` FD change or `0672c87a` `AmSocketServer` early-return change.
