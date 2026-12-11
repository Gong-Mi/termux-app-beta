# Android ART am/local-socket behavior probe

This probe runs the real `termux-shared` Java socket and am-server classes in the device's Android ART runtime (`app_process64`), without installing an APK, using Termux bootstrap, calling `su`, or contacting the network.

## What it verifies

1. The production `LocalSocketManager`, `LocalServerSocket`, JNI `liblocal-socket.so`, `LocalClientSocket`, and `AmSocketServer` handle an abstract-namespace AF_UNIX socket. A test-owned JNI peer opens it with the same full `sockaddr_un` length as the production binder, sends the harmless `to-intent-uri -a android.intent.action.VIEW` request, and reads the complete NUL-delimited exit-code/stdout/stderr response through EOF; the Java app-process runs the production `TermuxAmSocketServer.TermuxAmSocketServerClient` callback and validates the response. The command only formats an `Intent`; it does not start an activity, service, or broadcast. On this Android 17 image both direct `Intent.toUri(URI_INTENT_SCHEME)` and `/system/bin/am to-intent-uri -a android.intent.action.VIEW` returned `intent:` (plus newline), so the response assertion uses that observed output rather than assuming the action appears in the URI.
2. A second client sends that request and closes before the server can write its response. The probe requires the real write-error callback, completion of the production client handler without an uncaught exception, a still-live listener thread, and a successful third request on that listener (regression coverage for `0672c87a`).
3. `/proc/self/fd` socket links return to the server-only count after each client and to the original count after server shutdown (regression coverage for `0b3f29a2`). The receipt includes descriptor targets and counts.

All waits poll observed conditions against monotonic deadlines. ART receives a read-only DEX JAR and read-only native libraries. The newest installed `d8` is tried first; a version that exits without emitting a nonempty DEX is skipped.

## Regression fixed

Commit `0b3f29a2` added a `SocketInputStream.close()` override that closes the entire `LocalClientSocket`. `AmSocketServer.processAmClient()` reads the request with `readDataOnInputStream(data, true)`, so closing the reader invalidated the shared duplex descriptor before the server could write its response. The unmodified production path reproduced this on ART as an empty response (`FIRST_RESPONSE_BYTES=0`) and nested local-socket error 208. Removing the input-stream override restores its previous close behavior: the socket owner closes the shared descriptor after sending, while the output-stream close override and `available()`'s use of `mFD` remain unchanged.

## Run

From the checkout root or any other directory:

```sh
./termux-shared/am-socket-art-behavior/run.sh
```

The runner takes the required Gradle lock and runs only this offline Java compile task:

```sh
flock ~/.hermes/cache/scratch/gradle-b4.lock bash ./gradlew --offline --console=plain \
  -PndkVersion=30.0.15729638 :termux-shared:compileDebugJavaWithJavac
```

It uses the already-built `termux-shared` arm64 debug native library and the locally cached `termux-am-library`, `hiddenapibypass`, and Guava AAR/JAR inputs. It compiles only the small test-owned abstract-socket connector with Termux Clang (outside Gradle); it does not run a Gradle native-build task or tests, install or stop packages, invoke `su`, or fetch dependencies. Missing cached inputs fail closed. Generated logs, copied libraries, Java classes, DEX, and proof summary are kept in a new directory under `~/.hermes/cache/scratch/sa-i/am-socket-art-*/`.

For a negative control, deliberately supply a missing runtime executable:

```sh
APP_PROCESS=/no/such/app_process64 ./termux-shared/am-socket-art-behavior/run.sh
```

That invocation must fail nonzero, print `missing executable: /no/such/app_process64` followed by `FAIL | preflight | required tool or generated resource missing`, and not start ART.

## Expected successful tail

Descriptor counts, fd numbers, byte counts, and the abstract socket name vary. A successful run contains these witnesses and ends with the markers below:

```text
PASS | complete am response | exit_code=0 stdout="intent:\n" stderr="" bytes=11 eof=true
PASS | early-close write failure | callback returned; listener_alive=true; write_error="...Broken pipe..."
PASS | next client after early close | exit_code=0 stdout="intent:\n" bytes=11
PASS | socket descriptors return to baseline | baseline=... final=...
AM_SOCKET_ART_BEHAVIOR_PASS
AM_SOCKET_ART_RUN_PASS
RUN_EXIT_CODE=0
```

## Boundaries

- `TermuxAmSocketServer.start(context)` is intentionally not called: it hardcodes a filesystem socket path, contrary to this probe's abstract-namespace/no-socket-file contract. Instead, the harness uses the production nested `TermuxAmSocketServerClient` and inherited `AmSocketServerClient` callback with a real `AmSocketServerRunConfig` whose path is abstract. The Termux wrapper's static lifecycle, filesystem path, notification behavior, and installed-app configuration are not tested.
- A minimal in-memory `Application` supplies the current UID, a `PackageManager` fixture for peer-UID naming, and no system services. The selected `to-intent-uri` command does not access services; this is not an installed Termux `Context` or proof of other `am` commands' permissions.
- The client endpoint is **not** Android's framework `LocalSocket`: direct abstract-name connections from it returned `Connection refused` (and a NUL-padded address returned `No such file or directory`) against the production JNI listener. The test-owned JNI connector instead uses the same full `sizeof(sockaddr_un)` address length as `createServerSocketNative`; the production `LocalClientSocket` remains the accepted server endpoint. This probe does not establish framework-`LocalSocket` interoperability.
- The probe uses the unmodified production `LocalSocketManager`, accepted `LocalClientSocket`, `AmSocketServerClient`, `processAmClient`, `sendResultToClient`, and Termux `am` callback. No socket manager or client adapter changes the `closeStreamOnFinish` argument. Before the fix, ART observed `FIRST_RESPONSE_BYTES=0`; the production write error wrapped nested error code 208 (`mFD == -1`) because `processAmClient` closed the input stream before it sent the response. The regression was introduced by `0b3f29a2` adding `SocketInputStream.close()` as a whole-socket close. The fix removes only that input-stream override: an input reader can close without destroying the duplex descriptor needed for the response, and the socket owner still closes the descriptor through the unchanged output-stream close path. The `available()` fix continues to use `mFD`; descriptor counts return to baseline after every request and server shutdown.
- The ART probe validates the full `exit_code\0stdout\0stderr` response, early peer close followed by a successful next client, and socket descriptor cleanup on the actual Android runtime. The JVM regression test isolates the stream ownership rule with a simulated transport; it does not claim to replace the real-socket ART coverage.
- The test checks native socket descriptor counts, not every non-socket descriptor or kernel allocation. It does not repeat Java path-length/native-boundary or native-only probes already covered by `termux-shared/local-socket-behavior/`, and it does not cover UI, performance, package lifecycle, or SELinux policy for cross-UID clients.

