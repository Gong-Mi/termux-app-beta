#!/usr/bin/env python3
"""Verify the TerminalSession PTY descriptor ownership contract.

This is intentionally a source contract, not a substitute for Android runtime
FD tracing. It protects the failure paths that pure-JVM tests cannot exercise:
independent dup ownership, rollback after partial dup failure, stream
registration after cleanup, and raw-FD close ordering.

Since 1c4aba2c the duplicated pair is owned by PtyStreamGate: it is registered
as one unit, each worker runs its syscall under its own direction monitor and
re-checks the close request inside that monitor, and closePtyStreams() takes
the pair back at most once through requestClose(). PtyStreamGateTest covers the
gate's own locking on the JVM; this file pins how TerminalSession uses it.
"""
from pathlib import Path
import re

SOURCE = Path("terminal-emulator/src/main/java/com/termux/terminal/TerminalSession.java")
text = SOURCE.read_text(encoding="utf-8")

# The raw master is allowed to be closed in the dup-failure rollback and in
# normal cleanup; worker threads must never reintroduce blocking Java stream
# ownership on any PTY descriptor (the L1-2 hang shape). Checked first so a
# regression to blocking streams reports its own reason.
if "new FileInputStream(" in text or "new FileOutputStream(" in text:
    raise SystemExit("FAIL: PTY worker threads must not use blocking stream ownership")


def fail(description: str) -> None:
    raise SystemExit(f"FAIL: missing PTY ownership contract: {description}")


def require(fragment: str, description: str, scope: str = text) -> None:
    if fragment not in scope:
        raise SystemExit(f"FAIL: missing PTY ownership contract: {description}\n  {fragment}")


def method_body(signature: str, description: str) -> str:
    """Source from a method signature to its own closing brace."""
    match = re.search(signature + r".*?\n    \}", text, re.S)
    if match is None:
        fail(description)
    return match.group(0)


require("inputFileDescriptor = Os.dup(terminalFileDescriptorWrapped);", "input duplicate")
require("outputFileDescriptor = Os.dup(terminalFileDescriptorWrapped);", "output duplicate")
require("final FileDescriptor inputDescriptor = inputFileDescriptor;", "stable input descriptor capture")
require("final FileDescriptor outputDescriptor = outputFileDescriptor;", "stable output descriptor capture")
require("Os.close(inputFileDescriptor);", "rollback closes first duplicate")
require("Os.close(outputFileDescriptor);", "rollback closes second duplicate when present")
# Audit L1-1: the dup'd descriptors must be closed in closePtyStreams too —
# stream.close() never closes them (libcore isFdOwner=false). The gate owns the
# pair: registered together, detached at most once, then closed explicitly.
require("mPtyGate.register(inputDescriptor, outputDescriptor);",
        "dup descriptor pair retained by the stream gate")
require("PtyStreamGate.Fds fds = mPtyGate.requestClose();",
        "cleanup detaches the pair through the gate")
require("if (fds == null) return;", "close acts only on the detached pair")
require("Os.close(fds.input);", "cleanup closes the detached input duplicate")
require("Os.close(fds.output);", "cleanup closes the detached output duplicate")
# Audit L1-2: the worker threads must run nonblocking I/O with a bounded poll
# loop and must re-check the close flag. A blocking write() on a full PTY master
# cannot be interrupted by close(), which used to leave the writer stuck after
# the child exited.
require("Os.fcntlInt(inputDescriptor, OsConstants.F_SETFL,", "nonblocking input descriptor setup")
require("Os.fcntlInt(outputDescriptor, OsConstants.F_SETFL,", "nonblocking output descriptor setup")
require("int read = readPtyNonblocking(inputDescriptor, buffer);",
        "reader uses the bounded poll loop")
require("if (!writePtyNonblocking(outputDescriptor, buffer, bytesToWrite)) return;",
        "writer uses the bounded poll loop")
require("Os.poll(new StructPollfd[]{pollFd}, 50)", "poll wait is bounded")
require("if (e.errno == OsConstants.EBADF) return false;", "own close is a quiet writer shutdown")
# The close request is re-checked inside the direction monitor, before the
# syscall: requestClose() publishes the request and then waits for that monitor,
# so a descriptor is never closed while a read or write is in flight on it.
reader = method_body(r"private int readPtyNonblocking\(", "readPtyNonblocking body")
require("synchronized (mPtyGate.inputMonitor()) {",
        "reader syscall runs under the input monitor", reader)
require("if (mPtyGate.isCloseRequested()) return -1;",
        "reader stop is rejected after close", reader)
require("Os.read(fd, buffer, 0, buffer.length);", "reader syscall", reader)
if not (reader.index("synchronized (mPtyGate.inputMonitor()) {")
        < reader.index("if (mPtyGate.isCloseRequested()) return -1;")
        < reader.index("Os.read(fd, buffer, 0, buffer.length);")):
    fail("reader checks the close request under the monitor before reading")
writer = method_body(r"private boolean writePtyNonblocking\(", "writePtyNonblocking body")
require("synchronized (mPtyGate.outputMonitor()) {",
        "writer syscall runs under the output monitor", writer)
require("if (mPtyGate.isCloseRequested()) return false;",
        "writer stop is rejected after close", writer)
require("Os.write(fd, buffer, offset, length - offset);", "writer syscall", writer)
if not (writer.index("synchronized (mPtyGate.outputMonitor()) {")
        < writer.index("if (mPtyGate.isCloseRequested()) return false;")
        < writer.index("Os.write(fd, buffer, offset, length - offset);")):
    fail("writer checks the close request under the monitor before writing")
# cleanup detaches the integer owner under the session lock, then closes the
# captured handle in finally. Checking the old live-field spelling rejects this
# safer transfer and does not protect exactly-once close.
require("private int mTerminalFileDescriptor = -1;", "unstarted raw FD sentinel")
method = re.search(r"void cleanupResources\((?:int|Integer) exitStatus\)\s*\{(.*?)\n    \}", text, re.S)
if method is None:
    fail("cleanupResources body")
cleanup = method.group(1)
require("if (!mResourcesClosed.compareAndSet(false, true)) return;",
        "exactly one cleanup owner", cleanup)
require("descriptor = mTerminalFileDescriptor;\n            mTerminalFileDescriptor = -1;",
        "raw master is captured then invalidated", cleanup)
close_order = re.search(
    r"closePtyStreams\(\);\s*\}\s*finally\s*\{(?:\s*//[^\n]*\n)*"
    r"\s*if \(descriptor >= 0\) JNI\.close\(descriptor\);", cleanup)
if close_order is None:
    fail("captured raw master closes in finally")
require("if (mShellPid <= 0 || mProcessExited || mProcessOwnershipLost) return;",
        "post-exit PID kill authority is revoked")
# A post-waitpid flag is too late: reserve the PID with WNOWAIT, revoke under
# the signal lock, then perform the actual reap. These remain source contracts.
require("int observedExit = JNI.waitForExit(watchedPid);", "observe child exit without reaping")
revocation = re.search(
    r"JNI\.waitForExit\(watchedPid\);\s*synchronized \(TerminalSession\.this\) \{.*?"
    r"mProcessExited = true;\s*\}\s*int processExitCode = JNI\.waitFor\(watchedPid\);", text, re.S)
if revocation is None:
    fail("revoke signal authority before reap")
signal_lock = re.search(
    r"synchronized \(this\) \{\s*if \(mShellPid <= 0 \|\| mProcessExited \|\| mProcessOwnershipLost\) return;"
    r"\s*try \{\s*Os\.kill\(mShellPid, OsConstants\.SIGKILL\);", text)
if signal_lock is None:
    fail("signal syscall is covered by revocation lock")
require("if (getPid() > 0 && !mProcessReaped && !mProcessOwnershipLost) return;",
        "failure completion waits for reap or explicit lost ownership")
native = Path("terminal-emulator/src/main/jni/termux.c").read_text(encoding="utf-8")
require("waitid(P_PID, (id_t) pid, &info, WEXITED | WNOWAIT)", "native PID reservation uses WNOWAIT", native)
for name, label in [("waitForExit", "observer retries EINTR"), ("waitFor", "reaper retries EINTR")]:
    body = re.search(r"JNIEXPORT jint JNICALL Java_com_termux_terminal_JNI_" + name +
                     r"\(.*?\n\}", native, re.S)
    if body is None:
        fail("native " + name)
    require("while (result < 0 && errno == EINTR);", label, body.group(0))

print(f"PASS PTY ownership contract: {SOURCE}")
