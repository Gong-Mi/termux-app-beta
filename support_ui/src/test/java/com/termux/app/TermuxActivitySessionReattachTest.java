package com.termux.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.termux.app.terminal.TermuxTerminalViewClient;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.Looper;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalFrameSink;
import com.termux.terminal.TerminalParserWorker;
import com.termux.view.TerminalViewClient;
import org.robolectric.Shadows;
import org.robolectric.annotation.LooperMode;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;
import com.termux.view.TerminalView;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;

/**
 * Activity recreation contract: a fresh TerminalView attaches an existing initialized session whose
 * dimensions already match. TerminalView.updateSize() then has no reason to emit onEmulatorSet(),
 * so the activity-session client must explicitly restart the cursor-blink path after attach.
 *
 * No PTY is started. The session, emulator and view are real; only the session callback and the
 * preference store are minimal fixtures.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class TermuxActivitySessionReattachTest {

    private static final class RecordingViewClient extends TermuxTerminalViewClient {
        int emulatorSetCalls;

        RecordingViewClient(TermuxActivity activity) {
            super(activity, null);
        }

        @Override
        public void onEmulatorSet() {
            emulatorSetCalls++;
        }
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                field.set(target, value);
                return;
            } catch (NoSuchFieldException next) {
                type = type.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static Object getField(Object target, String name) throws Exception {
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(target);
            } catch (NoSuchFieldException next) {
                type = type.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static Object noToastsProperties() throws Exception {
        Class<?> unsafeType = Class.forName("sun.misc.Unsafe");
        Field theUnsafe = unsafeType.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        Object unsafe = theUnsafe.get(null);
        Method allocate = unsafeType.getMethod("allocateInstance", Class.class);
        Class<?> propertiesType = Class.forName(
            "com.termux.shared.termux.settings.properties.TermuxAppSharedProperties");
        Class<?> sharedPropertiesType = Class.forName(
            "com.termux.shared.settings.properties.SharedProperties");
        Class<?> constantsType = Class.forName(
            "com.termux.shared.termux.settings.properties.TermuxPropertyConstants");

        Object properties = allocate.invoke(unsafe, propertiesType);
        Object sharedProperties = allocate.invoke(unsafe, sharedPropertiesType);
        String key = (String) constantsType.getField("KEY_DISABLE_TERMINAL_SESSION_CHANGE_TOAST").get(null);
        Map<String, Object> values = new HashMap<>();
        values.put(key, true);
        values.put((String) constantsType.getField("KEY_TERMINAL_CURSOR_STYLE").get(null),
            constantsType.getField("DEFAULT_IVALUE_TERMINAL_CURSOR_STYLE").get(null));
        setField(sharedProperties, "mMap", values);
        setField(sharedProperties, "mLock", new Object());
        setField(properties, "mSharedProperties", sharedProperties);
        return properties;
    }

    private static TerminalSession initializedSession(int columns, int rows, int cellWidth, int cellHeight)
            throws Exception {
        TerminalSessionClient client = (TerminalSessionClient) Proxy.newProxyInstance(
            TerminalSessionClient.class.getClassLoader(),
            new Class<?>[]{TerminalSessionClient.class},
            (proxy, method, args) -> null);
        TerminalSession session = new TerminalSession(
            "/unused", "/", new String[0], new String[0], 100, client);
        TerminalEmulator emulator = new TerminalEmulator(
            session, columns, rows, cellWidth, cellHeight, 100, client);
        setField(session, "mEmulator", emulator);
        return session;
    }

    private static void awaitAndDraw(TerminalView view, int[] notifications, int after, Canvas canvas)
            throws Exception {
        long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (notifications[0] == after && System.nanoTime() < limit) {
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            if (notifications[0] == after) Thread.sleep(2);
        }
        assertTrue("missing Activity client notification", notifications[0] > after);
        Method draw = TerminalView.class.getDeclaredMethod("onDraw", Canvas.class);
        draw.setAccessible(true);
        draw.invoke(view, canvas);
        assertTrue(view.getCurrentRenderFrame() != null);
    }

    /** Observe only after the real Activity client runs: the visible/current checks and
     * Activity.runOnUiThread dispatch must lead all the way back into the View. */
    @Test @LooperMode(LooperMode.Mode.PAUSED)
    public void historyDragSurvivesVisibleActivityCallbackAndDraw() throws Exception {
        TermuxActivity activity = Robolectric.buildActivity(TermuxActivity.class).get();
        TerminalView view = new TerminalView(activity, null);
        activity.mTerminalView = view;
        setField(activity, "mIsVisible", true);
        setField(activity, "mProperties", noToastsProperties());
        view.setTerminalViewClient((TerminalViewClient) Proxy.newProxyInstance(
            TerminalViewClient.class.getClassLoader(), new Class<?>[]{TerminalViewClient.class},
            (p, m, a) -> m.getReturnType() == boolean.class ? false : null));
        view.setTextSize(18);
        setField(view.mRenderer, "mFontWidth", 8f);
        setField(view.mRenderer, "mFontLineSpacing", 16);
        setField(view.mRenderer, "mFontLineSpacingAndAscent", 4);
        view.layout(0, 0, 320, 132);
        TerminalSession session = initializedSession(40, 8, 8, 16);
        TerminalEmulator emulator = (TerminalEmulator) getField(session, "mEmulator");
        byte[] data = "A\r\nB\r\nC\r\nD\r\nE\r\nF\r\nG\r\nH\r\nI\r\nJ\r\nK\r\nL".getBytes(StandardCharsets.UTF_8);
        emulator.append(data, data.length);
        TerminalSessionClient client = (TerminalSessionClient) Class.forName(
            "com.termux.app.terminal.TermuxTerminalSessionActivityClient")
            .getConstructor(TermuxActivity.class).newInstance(activity);
        int[] notifications = {0};
        session.updateTerminalSessionClient((TerminalSessionClient) Proxy.newProxyInstance(
            TerminalSessionClient.class.getClassLoader(), new Class<?>[]{TerminalSessionClient.class},
            (p, m, a) -> {
                Object result = m.invoke(client, a);
                if (m.getName().equals("onTextChanged")) {
                    assertSame(Looper.getMainLooper(), Looper.myLooper());
                    notifications[0]++;
                }
                return result;
            }));
        Object input = getField(session, "mProcessToTerminalIOQueue");
        TerminalParserWorker worker = TerminalParserWorker.class.getConstructor(TerminalEmulator.class,
            input.getClass(), TerminalFrameSink.class, TerminalSessionClient.class,
            TerminalSession.class, int.class, int.class).newInstance(emulator, input, null,
                getField(session, "mEmulatorClient"), session, 4096, 4096);
        setField(session, "mParserWorker", worker);
        Canvas canvas = new Canvas(Bitmap.createBitmap(320, 132, Bitmap.Config.ARGB_8888));
        view.attachSession(session);
        assertSame(session, activity.getCurrentSession());
        worker.start();
        try {
            awaitAndDraw(view, notifications, 0, canvas);
            assertEquals(0, view.getRenderedViewportTopRow());
            Method drag = TerminalView.class.getDeclaredMethod("doScroll", android.view.MotionEvent.class, int.class);
            drag.setAccessible(true);
            int before = notifications[0];
            drag.invoke(view, null, -2);
            awaitAndDraw(view, notifications, before, canvas);
            assertEquals("main callback must preserve scroll intent", -2, view.getTopRow());
            assertEquals(-2, view.getRenderedViewportTopRow());
            assertTrue(view.getCurrentRenderFrame().screen.getTranscriptText().startsWith("C"));
            // If the real callback were filtered out, this follow-to-tail would never happen.
            before = notifications[0];
            Method write = input.getClass().getDeclaredMethod("write", byte[].class, int.class, int.class);
            write.setAccessible(true);
            byte[] more = "\r\nMORE".getBytes(StandardCharsets.UTF_8);
            assertTrue((boolean) write.invoke(input, more, 0, more.length));
            worker.requestAppend();
            awaitAndDraw(view, notifications, before, canvas);
            assertEquals(0, view.getTopRow());
            if (view.getRenderedViewportTopRow() != 0)
                awaitAndDraw(view, notifications, notifications[0], canvas);
            assertTrue(view.getCurrentRenderFrame().screen.getTranscriptText().contains("MORE"));
        } finally {
            worker.stop();
            assertTrue(worker.awaitStopped(3000));
        }
    }

    @Test
    public void attachingInitializedSessionRestartsBlinkerWhenUpdateSizeEmitsNothing() throws Exception {
        TermuxActivity activity = Robolectric.buildActivity(TermuxActivity.class).get();
        TerminalView view = new TerminalView(activity, null);
        view.setTextSize(12);
        // Robolectric's host font metrics can be zero; pin the geometry used by updateSize().
        setField(view.mRenderer, "mFontWidth", 8.0f);
        setField(view.mRenderer, "mFontLineSpacing", 16);
        setField(view.mRenderer, "mFontLineSpacingAndAscent", 16);
        view.layout(0, 0, 800, 480);

        int cellWidth = (int) view.mRenderer.getFontWidth();
        int cellHeight = view.mRenderer.getFontLineSpacing();
        int fontLineSpacingAndAscent = (Integer) getField(view.mRenderer, "mFontLineSpacingAndAscent");
        int columns = Math.max(4, (int) (view.getWidth() / view.mRenderer.getFontWidth()));
        int rows = Math.max(4, (view.getHeight() - fontLineSpacingAndAscent) / cellHeight);
        TerminalSession session = initializedSession(columns, rows, cellWidth, cellHeight);
        assertTrue("fixture: emulator must already be initialized", session.isEmulatorInitialized());

        RecordingViewClient viewClient = new RecordingViewClient(activity);
        activity.mTerminalView = view;
        activity.mTermuxTerminalViewClient = viewClient;
        view.setTerminalViewClient(viewClient);
        setField(activity, "mIsVisible", true);
        setField(activity, "mProperties", noToastsProperties());

        Class<?> sessionClientType = Class.forName(
            "com.termux.app.terminal.TermuxTerminalSessionActivityClient");
        Object sessionClient = sessionClientType.getConstructor(TermuxActivity.class).newInstance(activity);
        Method setCurrentSession = sessionClientType.getMethod("setCurrentSession", TerminalSession.class);
        setCurrentSession.invoke(sessionClient, session);

        assertSame("fixture: the real view must attach the session", session, view.getCurrentSession());
        assertEquals("attach without an updateSize callback must still restart the blinker path",
            1, viewClient.emulatorSetCalls);

        setCurrentSession.invoke(sessionClient, session);
        assertEquals("reselecting the attached session must not start another blinker",
            1, viewClient.emulatorSetCalls);
    }
}
