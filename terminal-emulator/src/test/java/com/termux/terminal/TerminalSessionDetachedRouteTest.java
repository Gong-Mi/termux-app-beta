package com.termux.terminal;

import junit.framework.TestCase;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Real TerminalSession routing under the existing mockable-Android JVM boundary; no PTY. */
public class TerminalSessionDetachedRouteTest extends TestCase {
    private static final class Fixture {
        final TerminalSession session;
        final TerminalEmulator emulator;

        Fixture() {
            TerminalSessionClient client = (TerminalSessionClient) Proxy.newProxyInstance(
                TerminalSessionClient.class.getClassLoader(), new Class<?>[] { TerminalSessionClient.class },
                (proxy, method, args) -> null);
            session = new TerminalSession("/unused", "/unused", new String[0], new String[0], null, client);
            emulator = new TerminalEmulator(session, 40, 4, 8, 16, null, client);
            session.mEmulator = emulator;
            session.setFrameSink(new TerminalFrameSink() {
                @Override public void publishFrame(TerminalModelFrame frame) { }
            });
        }

        void append(String text) {
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            emulator.append(bytes, bytes.length);
        }

        TerminalModelFrame frame() {
            return new TerminalModelFrame(emulator, 0, null, 0);
        }

        TerminalFrameSink route() throws Exception {
            Field field = TerminalSession.class.getDeclaredField("mFrameSink");
            field.setAccessible(true);
            return (TerminalFrameSink) field.get(session);
        }
    }

    private static TerminalParserWorker installWorker(Fixture f) throws Exception {
        TerminalParserWorker worker = new TerminalParserWorker(f.emulator, f.session.mProcessToTerminalIOQueue,
            f.route(), f.session.mClient, f.session, 4096, 4096);
        Field field = TerminalSession.class.getDeclaredField("mParserWorker");
        field.setAccessible(true);
        field.set(f.session, worker);
        return worker;
    }

    public void testFinishWhileDetachedReplaysLiveTailAfterWorkerStops() throws Exception {
        Fixture f = new Fixture();
        f.append("a\r\nb\r\nc\r\nd\r\ne\r\ntail");
        TerminalParserWorker worker = installWorker(f);
        f.session.detachFrameSink();
        worker.requestViewport(-2);
        worker.requestFinish(7);
        worker.start();
        try {
            assertTrue(worker.awaitStopped(3000));
            assertNull(f.session.getFailureCause());
            assertFalse(f.route().shouldCaptureSnapshot());
            List<TerminalModelFrame> seen = new ArrayList<>();
            f.session.setFrameSink(frame -> {
                assertFalse("never call a view under the session lock", Thread.holdsLock(f.session));
                seen.add(frame);
            });
            assertEquals(1, seen.size());
            assertEquals(0, seen.get(0).topRow);
            assertTrue(seen.get(0).screen.getTranscriptText().contains("tail"));
            assertTrue(seen.get(0).screen.getTranscriptText().contains("Process completed (code 7)"));
            f.session.detachFrameSink();
            f.session.setFrameSink(seen::add);
            assertEquals(2, seen.size());
            assertSame(seen.get(0), seen.get(1));
        } finally {
            worker.stop();
            assertTrue(worker.awaitStopped(3000));
        }
    }

    public void testStoppedHistoryCanMoveAndReturnToTailWithoutWorker() throws Exception {
        Fixture f = new Fixture();
        f.append("first\r\nsecond\r\nthird\r\nfourth\r\nfifth\r\nlast");
        TerminalParserWorker worker = installWorker(f);
        worker.requestFinish(7);
        worker.start();
        try {
            assertTrue(worker.awaitStopped(3000));
            List<TerminalModelFrame> seen = new ArrayList<>();
            f.session.setFrameSink(frame -> {
                assertFalse(Thread.holdsLock(f.session));
                assertFalse(Thread.holdsLock(f.emulator));
                seen.add(frame);
            });
            assertEquals(1, seen.size());
            TerminalModelFrame tail = seen.get(0);
            assertTrue(tail.activeTranscriptRows > 1);
            f.session.setViewport(-999);
            assertEquals("stopped viewport must publish history", 2, seen.size());
            assertEquals(-tail.activeTranscriptRows, seen.get(1).topRow);
            assertTrue(seen.get(1).screen.getTranscriptText().contains("first"));
            f.session.setViewport(-1);
            assertEquals(-1, seen.get(2).topRow);
            f.session.setViewport(0);
            assertSame(tail, seen.get(3));
            assertTrue(seen.get(3).screen.getTranscriptText().contains("Process completed"));
            assertFalse(f.session.isRunning());
            assertTrue(worker.isStopped());
        } finally {
            worker.stop();
            assertTrue(worker.awaitStopped(3000));
        }
    }

    public void testFailedWithoutWorkerCanBrowseHistory() {
        Fixture f = new Fixture();
        f.append("head\r\nb\r\nc\r\nd\r\ne");
        f.session.onParserWorkerFailure(new IllegalStateException("fixture"));
        List<TerminalModelFrame> frames = new ArrayList<>();
        f.session.setFrameSink(frames::add);
        f.session.setViewport(-1);
        assertEquals(2, frames.size());
        assertEquals(-1, frames.get(1).topRow);
        f.session.setViewport(0);
        assertTrue(frames.get(2).screen.getTranscriptText().contains("Session failed"));
    }

    public void testFailureWhileDetachedRetainsFailureBanner() {
        Fixture f = new Fixture();
        f.append("before failure");
        f.session.detachFrameSink();
        f.session.onParserWorkerFailure(new IllegalStateException("fixture"));
        List<TerminalModelFrame> seen = new ArrayList<>();
        f.session.setFrameSink(seen::add);
        assertEquals(1, seen.size());
        String text = seen.get(0).screen.getTranscriptText();
        assertTrue(text.contains("before failure"));
        assertTrue(text.contains("Session failed"));
    }

    public void testRealDetachDropsOldSnapshotAndReadsCurrentEmulator() throws Exception {
        Fixture f = new Fixture();
        f.append("old");
        f.route().publishFrame(f.frame());
        assertTrue(f.session.getScreenTranscriptText().toString().contains("old"));
        f.session.detachFrameSink();
        assertFalse(f.route().shouldCaptureSnapshot());
        f.append("new\033[?25l\033[?1000h");
        assertTrue("real detach must not serve the cached pre-detach transcript",
            f.session.getScreenTranscriptText().toString().contains("oldnew"));
        assertFalse("cursor mode must come from current emulator", f.session.isCursorEnabled());
        assertTrue("mouse tracking mode must come from current emulator", f.session.isMouseTrackingActive());
        assertEquals(f.emulator.getCursorCol(), f.session.getCursorCol());
        assertEquals(f.emulator.getCumulativeScrollRows(), f.session.getCumulativeScrollRows());
    }

    public void testInFlightOldRouteCannotRepopulateDetachedCache() throws Exception {
        Fixture f = new Fixture();
        f.append("old");
        TerminalFrameSink oldRoute = f.route();
        TerminalModelFrame oldFrame = f.frame();
        oldRoute.publishFrame(oldFrame);
        f.session.detachFrameSink();
        f.append("new");
        oldRoute.publishFrame(oldFrame);
        assertTrue("an in-flight retired route must not restore an old cached frame",
            f.session.getScreenTranscriptText().toString().contains("oldnew"));
    }

    public void testRetiredRouteCannotReplaceReattachedSnapshot() throws Exception {
        Fixture f = new Fixture();
        f.append("old");
        TerminalFrameSink oldRoute = f.route();
        TerminalModelFrame oldFrame = f.frame();
        oldRoute.publishFrame(oldFrame);
        f.session.detachFrameSink();
        f.append("new");
        f.session.setFrameSink(new TerminalFrameSink() {
            @Override public void publishFrame(TerminalModelFrame frame) { }
        });
        f.route().publishFrame(f.frame());
        oldRoute.publishFrame(oldFrame);
        assertTrue("reattachment must retain its own new snapshot",
            f.session.getScreenTranscriptText().toString().contains("oldnew"));
    }
}
