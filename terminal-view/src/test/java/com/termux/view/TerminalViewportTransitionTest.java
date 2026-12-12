package com.termux.view;

import static org.junit.Assert.*;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.Looper;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalFrameSink;
import com.termux.terminal.TerminalModelFrame;
import com.termux.terminal.TerminalParserWorker;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.LooperMode;

/** Real Session, Worker, mailbox, View and main-thread dispatch. No native child. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, shadows = TerminalViewportTransitionTest.WindowSize.class,
    instrumentedPackages = "com.termux.terminal")
@ConscryptMode(ConscryptMode.Mode.OFF)
@LooperMode(LooperMode.Mode.PAUSED)
public class TerminalViewportTransitionTest {
    @Implements(className = "com.termux.terminal.JNI", isInAndroidSdk = false)
    public static class WindowSize {
        static final List<String> requests = new ArrayList<>();
        @Implementation protected static void __staticInitializer__() { }
        @Implementation protected static int createSubprocess(String cmd, String cwd, String[] args, String[] env,
                int[] pid, int rows, int cols, int cellWidth, int cellHeight) {
            throw new IllegalStateException("synthetic spawn failure");
        }
        @Implementation protected static void setPtyWindowSize(int fd, int rows, int cols, int w, int h) {
            requests.add(cols + "x" + rows);
        }
    }

    private static Field field(Object o, String name) throws Exception {
        Field f = o.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static final class Fixture implements AutoCloseable {
        final TerminalView view = new TerminalView(RuntimeEnvironment.getApplication(), null);
        final Canvas canvas = new Canvas(Bitmap.createBitmap(320, 160, Bitmap.Config.ARGB_8888));
        final TerminalSession session;
        final TerminalEmulator em;
        final TerminalParserWorker worker;
        final Object input;
        int callbacks;
        TerminalView receiver = view;

        Fixture() throws Exception {
            TerminalSessionClient client = (TerminalSessionClient) Proxy.newProxyInstance(
                TerminalSessionClient.class.getClassLoader(), new Class<?>[]{TerminalSessionClient.class},
                (p, m, a) -> {
                    if (m.getName().equals("onTextChanged")) {
                        assertSame(Looper.getMainLooper(), Looper.myLooper());
                        callbacks++;
                        receiver.onScreenUpdated();
                    }
                    return null;
                });
            session = new TerminalSession("/unused", "/", new String[0], new String[0], 100, client);
            em = new TerminalEmulator(session, 40, 8, 8, 16, 100, client);
            byte[] seed = "A\r\nB\r\nC\r\nD\r\nE\r\nF\r\nG\r\nH\r\nI\r\nJ\r\nK\r\nL".getBytes(StandardCharsets.UTF_8);
            em.append(seed, seed.length);
            field(session, "mEmulator").set(session, em);
            input = field(session, "mProcessToTerminalIOQueue").get(session);
            worker = TerminalParserWorker.class.getConstructor(TerminalEmulator.class, input.getClass(),
                TerminalFrameSink.class, TerminalSessionClient.class, TerminalSession.class, int.class, int.class)
                .newInstance(em, input, null, field(session, "mEmulatorClient").get(session), session, 4096, 4096);
            field(session, "mParserWorker").set(session, worker);
            view.setTerminalViewClient((TerminalViewClient) Proxy.newProxyInstance(TerminalViewClient.class.getClassLoader(),
                new Class<?>[]{TerminalViewClient.class}, (p, m, a) -> m.getReturnType() == boolean.class ? false : null));
            view.setTextSize(18);
            field(view.mRenderer, "mFontWidth").set(view.mRenderer, 8f);
            field(view.mRenderer, "mFontLineSpacing").set(view.mRenderer, 16);
            field(view.mRenderer, "mFontLineSpacingAndAscent").set(view.mRenderer, 4);
            view.layout(0, 0, 320, 132);
            view.attachSession(session);
        }

        void nextFrame() throws Exception {
            int old = callbacks;
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
            while (callbacks == old && System.nanoTime() < end) {
                Shadows.shadowOf(Looper.getMainLooper()).idle();
                if (callbacks == old) Thread.sleep(2);
            }
            assertTrue("worker must dispatch a visible model", callbacks > old);
            view.onDraw(canvas);
            assertNotNull(view.getCurrentRenderFrame());
        }

        void append(String text) throws Exception {
            byte[] b = text.getBytes(StandardCharsets.UTF_8);
            Method write = input.getClass().getDeclaredMethod("write", byte[].class, int.class, int.class);
            write.setAccessible(true);
            assertTrue((boolean) write.invoke(input, b, 0, b.length));
            worker.requestAppend();
        }

        @Override public void close() throws Exception {
            field(session, "mTerminalFileDescriptor").set(session, -1);
            worker.stop();
            assertTrue(worker.awaitStopped(3000));
        }
    }

    @Test public void failedSpawnIsReportedBySessionNotThrownOutOfViewLayout() throws Exception {
        TerminalView view = new TerminalView(RuntimeEnvironment.getApplication(), null);
        int[] finished = {0};
        TerminalSessionClient client = (TerminalSessionClient) Proxy.newProxyInstance(
            TerminalSessionClient.class.getClassLoader(), new Class<?>[]{TerminalSessionClient.class},
            (p, m, a) -> {
                if (m.getName().equals("onSessionFinished")) finished[0]++;
                return null;
            });
        TerminalSession session = new TerminalSession("/unused", "/", new String[0], new String[0], 100, client);
        view.setTerminalViewClient((TerminalViewClient) Proxy.newProxyInstance(TerminalViewClient.class.getClassLoader(),
            new Class<?>[]{TerminalViewClient.class}, (p, m, a) -> m.getReturnType() == boolean.class ? false : null));
        view.setTextSize(18);
        field(view.mRenderer, "mFontWidth").set(view.mRenderer, 8f);
        field(view.mRenderer, "mFontLineSpacing").set(view.mRenderer, 16);
        field(view.mRenderer, "mFontLineSpacingAndAscent").set(view.mRenderer, 4);
        view.attachSession(session);
        view.layout(0, 0, 480, 160);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals("synthetic spawn failure", session.getFailureCause().getMessage());
        assertEquals(1, finished[0]);
        assertFalse(session.isRunning());
        assertNull(session.getProcessExitStatus());
        assertTrue(((TerminalParserWorker) field(session, "mParserWorker").get(session)).awaitStopped(3000));
        view.onDraw(new Canvas(Bitmap.createBitmap(480, 160, Bitmap.Config.ARGB_8888)));
        assertTrue(view.getCurrentRenderFrame().screen.getTranscriptText().contains("Session failed"));
    }

    @Test public void viewportCallbackMustNotUndoDragButRealOutputFollowsTail() throws Exception {
        try (Fixture f = new Fixture()) {
            f.worker.start();
            f.nextFrame();
            assertFalse(f.session.isAutoScrollDisabled());
            f.view.doScroll(null, -2);
            f.nextFrame();
            assertEquals("viewport-only publication must not follow the tail", -2, f.view.getTopRow());
            assertEquals(-2, f.view.getRenderedViewportTopRow());
            f.worker.requestFramePublish();
            f.nextFrame();
            assertEquals(-2, f.view.getRenderedViewportTopRow());
            f.append("\r\nNEW");
            f.nextFrame();
            assertEquals("real output follows the tail", 0, f.view.getTopRow());
            if (f.view.getRenderedViewportTopRow() != 0) f.nextFrame();
            assertEquals(0, f.view.getRenderedViewportTopRow());
            assertTrue(f.view.getCurrentRenderFrame().screen.getTranscriptText().contains("NEW"));
        }
    }

    @Test public void resizeBackToPublishedDimensionsBeforeWorkerRuns() throws Exception {
        try (Fixture f = new Fixture()) {
            WindowSize.requests.clear();
            field(f.session, "mTerminalFileDescriptor").set(f.session, 123456);
            // Deliberately hold the worker until both UI events have been handed off.
            f.view.layout(0, 0, 320, 68);
            assertEquals("40x4", WindowSize.requests.get(0));
            f.view.layout(0, 0, 320, 132);
            f.view.updateSize();
            assertEquals("A→B→A must send both window sizes, repeated A must dedupe", 2, WindowSize.requests.size());
            assertEquals("40x8", WindowSize.requests.get(1));
            f.worker.start();
            f.worker.stop();
            assertTrue(f.worker.awaitStopped(3000));
            assertEquals(8, f.em.getScreen().getActiveRows() - f.em.getScreen().getActiveTranscriptRows());
            assertNull(f.session.getFailureCause());
        }
    }

    @Test public void newAttachmentResetsTheWorkerAndViewToTheSameViewport() throws Exception {
        try (Fixture f = new Fixture()) {
            f.worker.start();
            f.nextFrame();
            f.view.doScroll(null, -2);
            f.nextFrame();
            assertEquals(-2, f.view.getRenderedViewportTopRow());
            TerminalView next = new TerminalView(RuntimeEnvironment.getApplication(), null);
            next.setTextSize(18);
            next.setTerminalViewClient(f.view.mClient);
            int old = f.callbacks;
            f.receiver = next;
            next.attachSession(f.session);
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
            while (old == f.callbacks && System.nanoTime() < end) {
                Shadows.shadowOf(Looper.getMainLooper()).idle();
                if (old == f.callbacks) Thread.sleep(2);
            }
            assertTrue(f.callbacks > old);
            next.onDraw(f.canvas);
            assertNotNull(next.getCurrentRenderFrame());
            assertEquals(0, next.getTopRow());
            assertEquals("re-attach must not replay the previous View's offset", 0, next.getRenderedViewportTopRow());
        }
    }

    @Test public void pinnedHistoryAndReEnablingFollowWorkEvenWithoutMoreOutput() throws Exception {
        try (Fixture f = new Fixture()) {
            f.worker.start();
            f.nextFrame();
            f.session.requestToggleAutoScrollDisabled();
            f.nextFrame();
            f.view.doScroll(null, -2);
            f.nextFrame();
            assertEquals(-2, f.view.getRenderedViewportTopRow());
            f.append("\r\nmore");
            f.nextFrame();
            assertEquals(-3, f.view.getTopRow());
            if (f.view.getRenderedViewportTopRow() != -3) f.nextFrame();
            assertEquals(-3, f.view.getRenderedViewportTopRow());
            f.session.requestToggleAutoScrollDisabled();
            f.nextFrame();
            assertEquals(0, f.view.getTopRow());
            if (f.view.getRenderedViewportTopRow() != 0) f.nextFrame();
            assertEquals(0, f.view.getRenderedViewportTopRow());
        }
    }

    @Test public void lateOldViewSwitchDoesNotDisconnectNewView() throws Exception {
        try (Fixture f = new Fixture(); Fixture other = new Fixture()) {
            TerminalView newer = new TerminalView(RuntimeEnvironment.getApplication(), null);
            newer.attachSession(f.session);
            f.view.attachSession(other.session);
            TerminalFrameSink sink = (TerminalFrameSink) field(f.session, "mFrameSink").get(f.session);
            sink.publishFrame(new TerminalModelFrame(f.em, 0, null, 0));
            assertEquals("newer view lost its route", 1, newer.getPublishedFrameCount());
        }
    }
}
