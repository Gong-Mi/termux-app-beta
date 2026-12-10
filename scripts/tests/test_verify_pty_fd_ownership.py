#!/usr/bin/env python3
"""Exercise the actual source guard with a safe ownership transfer and bad variants.

These are guard detection controls, not native FD behavior acceptance.
"""
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

SCRIPT = Path(__file__).resolve().parents[1] / 'verify_pty_fd_ownership.py'
RELATIVE = Path('terminal-emulator/src/main/java/com/termux/terminal/TerminalSession.java')
SOURCE = (SCRIPT.parent.parent / RELATIVE).read_text(encoding='utf-8')
NATIVE_RELATIVE = Path('terminal-emulator/src/main/jni/termux.c')
NATIVE = (SCRIPT.parent.parent / NATIVE_RELATIVE).read_text(encoding='utf-8')


class PtyOwnershipGuardTest(unittest.TestCase):
    def run_guard(self, source, native=NATIVE):
        with tempfile.TemporaryDirectory(prefix='pty-source-guard-') as tmp:
            target = Path(tmp) / RELATIVE
            target.parent.mkdir(parents=True)
            target.write_text(source, encoding='utf-8')
            native_target = Path(tmp) / NATIVE_RELATIVE
            native_target.parent.mkdir(parents=True)
            native_target.write_text(native, encoding='utf-8')
            return subprocess.run([sys.executable, str(SCRIPT)], cwd=tmp,
                                  env=dict(os.environ, LLVM_PROFILE_FILE='/dev/null'),
                                  capture_output=True, text=True, timeout=15)

    def reject(self, old, new, reason):
        self.assertEqual(1, SOURCE.count(old), 'the mutation must alter one real source edge')
        result = self.run_guard(SOURCE.replace(old, new, 1))
        self.assertNotEqual(0, result.returncode)
        self.assertIn(reason, result.stdout + result.stderr)

    def test_safe_captured_owner_and_finally_close_is_accepted(self):
        result = self.run_guard(SOURCE)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn('PASS PTY ownership contract', result.stdout)

    def test_missing_captured_raw_close_is_rejected(self):
        self.reject('if (descriptor >= 0) JNI.close(descriptor);',
                    '/* lost raw owner close */', 'captured raw master closes in finally')

    def test_closing_invalidated_live_field_instead_of_captured_owner_is_rejected(self):
        self.reject('if (descriptor >= 0) JNI.close(descriptor);',
                    'if (descriptor >= 0) JNI.close(mTerminalFileDescriptor);',
                    'captured raw master closes in finally')

    def test_missing_raw_handle_invalidation_is_rejected(self):
        self.reject('descriptor = mTerminalFileDescriptor;\n            mTerminalFileDescriptor = -1;',
                    'descriptor = mTerminalFileDescriptor; /* live handle left positive */',
                    'raw master is captured then invalidated')

    def test_missing_single_cleanup_owner_is_rejected(self):
        self.reject('if (!mResourcesClosed.compareAndSet(false, true)) return;',
                    '/* duplicate cleanup admitted */', 'exactly one cleanup owner')

    def test_unstarted_session_must_not_own_stdin(self):
        self.reject('private int mTerminalFileDescriptor = -1;',
                    'private int mTerminalFileDescriptor = 0;', 'unstarted raw FD sentinel')

    def test_native_observer_must_keep_the_pid_reserved(self):
        old = 'WEXITED | WNOWAIT'
        self.assertEqual(1, NATIVE.count(old))
        result = self.run_guard(SOURCE, NATIVE.replace(old, 'WEXITED', 1))
        self.assertNotEqual(0, result.returncode)
        self.assertIn('native PID reservation uses WNOWAIT', result.stdout + result.stderr)

    def test_observer_cannot_use_the_reaping_wait(self):
        self.reject('int observedExit = JNI.waitForExit(watchedPid);',
                    'int observedExit = JNI.waitFor(watchedPid);', 'observe child exit without reaping')

    def test_failure_callback_cannot_run_before_reap(self):
        self.reject('if (getPid() > 0 && !mProcessReaped && !mProcessOwnershipLost) return;',
                    'if (getPid() > 0 && !mProcessExited && !mProcessOwnershipLost) return;',
                    'failure completion waits for reap or explicit lost ownership')

    def test_blocking_output_descriptor_is_rejected(self):
        self.reject('Os.fcntlInt(outputDescriptor, OsConstants.F_SETFL,\n'
                    '                Os.fcntlInt(outputDescriptor, OsConstants.F_GETFL, 0) | OsConstants.O_NONBLOCK);',
                    '/* output descriptor left blocking */', 'nonblocking output descriptor setup')

    def test_writer_close_request_must_be_checked(self):
        self.reject('if (mPtyGate.isCloseRequested()) return false;',
                    '/* writer ignores close requests */', 'writer stop is rejected after close')

    def test_reader_close_request_must_be_checked(self):
        self.reject('if (mPtyGate.isCloseRequested()) return -1;',
                    '/* reader ignores close requests */', 'reader stop is rejected after close')

    def test_dup_pair_must_be_registered_with_the_gate(self):
        self.reject('mPtyGate.register(inputDescriptor, outputDescriptor);',
                    '/* pair never registered */',
                    'dup descriptor pair retained by the stream gate')

    def test_cleanup_must_close_the_detached_input_duplicate(self):
        self.reject('Os.close(fds.input);', '/* input duplicate leaked */',
                    'cleanup closes the detached input duplicate')

    def test_cleanup_must_close_the_detached_output_duplicate(self):
        self.reject('Os.close(fds.output);', '/* output duplicate leaked */',
                    'cleanup closes the detached output duplicate')

    def test_close_must_act_only_on_the_detached_pair(self):
        self.reject('if (fds == null) return;', '/* second close admitted */',
                    'close acts only on the detached pair')

    def test_reader_syscall_must_run_under_the_input_monitor(self):
        self.reject('synchronized (mPtyGate.inputMonitor()) {', '{',
                    'reader syscall runs under the input monitor')

    def test_writer_syscall_must_run_under_the_output_monitor(self):
        self.reject('synchronized (mPtyGate.outputMonitor()) {', '{',
                    'writer syscall runs under the output monitor')

    def test_reader_must_check_close_before_reading(self):
        # Both fragments stay in the source; only their order inside the
        # monitor changes, so only the ordering contract can reject it.
        self.reject('if (mPtyGate.isCloseRequested()) return -1;\n'
                    '                try {\n'
                    '                    int n = Os.read(fd, buffer, 0, buffer.length);',
                    'try {\n'
                    '                    int n = Os.read(fd, buffer, 0, buffer.length);\n'
                    '                    if (mPtyGate.isCloseRequested()) return -1;',
                    'reader checks the close request under the monitor before reading')

    def test_writer_must_check_close_before_writing(self):
        self.reject('if (mPtyGate.isCloseRequested()) return false;\n'
                    '                try {\n'
                    '                    int n = Os.write(fd, buffer, offset, length - offset);',
                    'try {\n'
                    '                    int n = Os.write(fd, buffer, offset, length - offset);\n'
                    '                    if (mPtyGate.isCloseRequested()) return false;',
                    'writer checks the close request under the monitor before writing')

    def test_raw_descriptor_cannot_be_given_to_a_blocking_stream(self):
        self.reject('int read = readPtyNonblocking(inputDescriptor, buffer);',
                    'int read = new FileInputStream(inputDescriptor).read(buffer);',
                    'must not use blocking stream ownership')


if __name__ == '__main__':
    unittest.main()
