package com.termux.view;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.content.Context;
import android.os.Looper;
import android.view.MotionEvent;

import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalFrameSink;
import com.termux.terminal.TerminalOutput;
import com.termux.terminal.TerminalParserWorker;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** End-to-end MotionEvent dispatch through TerminalView, not direct listener calls. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class TerminalViewTouchGestureTest {

    private static final class RecordingOutput extends TerminalOutput {
        @Override public void write(byte[] data, int offset, int count) { }
        @Override public void titleChanged(String oldTitle, String newTitle) { }
        @Override public void onCopyTextToClipboard(String text) { }
        @Override public void onPasteTextFromClipboard() { }
        @Override public void onBell() { }
        @Override public void onColorsChanged() { }
    }

    private static final class Fixture {
        final TerminalView view;
        int singleTaps;
        int longPresses;
        final List<Boolean> copyModes = new ArrayList<>();

        Fixture() throws Exception {
            Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
            Context context = activity;
            view = new TerminalView(context, null);
            activity.setContentView(view);
            view.setFocusableInTouchMode(true);
            view.setTextSize(20);

            TerminalSessionClient sessionClient = (TerminalSessionClient) Proxy.newProxyInstance(
                TerminalSessionClient.class.getClassLoader(), new Class<?>[]{TerminalSessionClient.class},
                (proxy, method, args) -> null);
            TerminalSession session = new TerminalSession("/unused", "/", new String[0], new String[0], 100,
                sessionClient);
            TerminalEmulator emulator = new TerminalEmulator(new RecordingOutput(), 40, 10, 8, 16, 100,
                sessionClient);
            // Seed transcript history so drag/fling are not clamped at the live end.
            for (int i = 0; i < 40; i++) {
                byte[] line = ("row " + i + "\r\n").getBytes(StandardCharsets.UTF_8);
                emulator.append(line, line.length);
            }
            setSessionField(session, "mEmulator", emulator);
            setSessionField(session, "mShellPid", 73104);
            // A real (not started) worker is enough for setViewport() to record the
            // main-thread viewport handoff; the gesture tests do not need PTY output.
            TerminalFrameSink frameSink = (TerminalFrameSink) Proxy.newProxyInstance(
                TerminalFrameSink.class.getClassLoader(), new Class<?>[]{TerminalFrameSink.class},
                (proxy, method, args) -> null);
            TerminalParserWorker worker = new TerminalParserWorker(emulator, null,
                frameSink, sessionClient, session, 64 * 1024, 32 * 1024);
            setSessionField(session, "mParserWorker", worker);
            view.mTermSession = session;
            // Robolectric's system font can report zero metrics; gesture logic only
            // needs stable cell geometry. Set it explicitly instead of laying out the
            // view (which would run updateSize and divide by the zero font width).
            setRendererField(view.mRenderer, "mFontWidth", 10f);
            setRendererField(view.mRenderer, "mFontLineSpacing", 20);
            setRendererField(view.mRenderer, "mFontAscent", -16);
            setRendererField(view.mRenderer, "mFontLineSpacingAndAscent", 4);
            view.setFocusable(true);
            view.setFocusableInTouchMode(true);
            view.requestFocus();

            view.setTerminalViewClient((TerminalViewClient) Proxy.newProxyInstance(
                TerminalViewClient.class.getClassLoader(), new Class<?>[]{TerminalViewClient.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "onSingleTapUp": singleTaps++; return null;
                        case "onLongPress": longPresses++; return false;
                        case "copyModeChanged": copyModes.add((Boolean) args[0]); return null;
                        case "onScale": return 1.0f;
                        default: return false;
                    }
                }));
        }

        void touch(int action, long downTime, long eventTime, float x, float y) {
            MotionEvent event = MotionEvent.obtain(downTime, eventTime, action, x, y, 0);
            try {
                assertTrue("TerminalView must consume the injected touch event", view.onTouchEvent(event));
            } finally {
                event.recycle();
            }
        }
    }

    private static void setSessionField(TerminalSession session, String name, Object value) throws Exception {
        Field field = TerminalSession.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(session, value);
    }

    private static Object sessionField(TerminalSession session, String name) throws Exception {
        Field field = TerminalSession.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(session);
    }

    private static void setRendererField(Object renderer, String name, Object value) throws Exception {
        Field field = renderer.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(renderer, value);
    }

    private static void idle(long millis) {
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(millis, TimeUnit.MILLISECONDS);
    }

    @Test
    public void singleTapDeliversClientCallback() throws Exception {
        Fixture f = new Fixture();
        f.touch(MotionEvent.ACTION_DOWN, 100, 100, 20, 30);
        f.touch(MotionEvent.ACTION_UP, 100, 160, 20, 30);
        idle(500);
        assertEquals("DOWN/UP must reach the real single-tap client callback", 1, f.singleTaps);
        assertEquals(0, f.longPresses);
    }

    @Test
    public void longPressStartsSelectionAndNotifiesClient() throws Exception {
        Fixture f = new Fixture();
        f.touch(MotionEvent.ACTION_DOWN, 100, 100, 20, 30);
        idle(700);
        assertEquals("holding DOWN must reach the long-press callback", 1, f.longPresses);
        assertTrue("unconsumed long press must enter text selection", f.view.isSelectingText());
        assertEquals("selection mode must be published to the client", 1, f.copyModes.size());
        assertTrue(f.copyModes.get(0));
        assertEquals("a long press is not also a single tap", 0, f.singleTaps);
    }

    @Test
    public void dragScrollUsesFontMetricsAndUpdatesViewport() throws Exception {
        Fixture f = new Fixture();
        f.view.setTopRow(-20);
        float spacing = f.view.mRenderer.mFontLineSpacing;
        f.touch(MotionEvent.ACTION_DOWN, 100, 100, 20, 100);
        f.touch(MotionEvent.ACTION_MOVE, 100, 180, 20, 100 + 2 * spacing);
        assertEquals("two line heights of downward dragging must move two rows back", -22, f.view.mTopRow);
        assertEquals("the session viewport must mirror the view's new row", f.view.mTopRow,
            sessionField(f.view.mTermSession, "mLastViewportTopRow"));
    }

    @Test
    public void flingAdvancesBothViewAndSessionViewport() throws Exception {
        Fixture f = new Fixture();
        f.view.setTopRow(-10);
        f.touch(MotionEvent.ACTION_DOWN, 100, 100, 20, 400);
        f.touch(MotionEvent.ACTION_MOVE, 100, 150, 20, 200);
        f.touch(MotionEvent.ACTION_UP, 100, 200, 20, 100);
        idle(2000);
        assertTrue("an upward fling must move the viewport toward the live end", f.view.mTopRow > -10);
        assertTrue("the viewport must remain clamped to the live end", f.view.mTopRow <= 0);
        assertEquals("the session must receive the fling's viewport", f.view.mTopRow,
            sessionField(f.view.mTermSession, "mLastViewportTopRow"));
    }
}
