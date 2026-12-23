package com.termux.view;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.view.InputDevice;
import android.view.MotionEvent;

import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalOutput;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;

/** Production-path audit contract for middle-button paste and mouse-wheel input. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class TerminalViewMouseButtonAuditTest {
    private static final class RecordingOutput extends TerminalOutput {
        int writes;
        @Override public void write(byte[] data, int offset, int count) { writes++; }
        @Override public void titleChanged(String oldTitle, String newTitle) { }
        @Override public void onCopyTextToClipboard(String text) { }
        @Override public void onPasteTextFromClipboard() { }
        @Override public void onBell() { }
        @Override public void onColorsChanged() { }
    }

    private static void setSessionField(TerminalSession session, String name, Object value) throws Exception {
        Field field = TerminalSession.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(session, value);
    }

    private static MotionEvent mouseEvent(long downTime, long eventTime, int action, int buttons) {
        MotionEvent.PointerProperties properties = new MotionEvent.PointerProperties();
        properties.id = 0;
        properties.toolType = MotionEvent.TOOL_TYPE_MOUSE;
        MotionEvent.PointerCoords coordinates = new MotionEvent.PointerCoords();
        coordinates.x = 12f;
        coordinates.y = 18f;
        coordinates.pressure = 1f;
        coordinates.size = 1f;
        return MotionEvent.obtain(downTime, eventTime, action, 1,
            new MotionEvent.PointerProperties[]{properties}, new MotionEvent.PointerCoords[]{coordinates},
            0, buttons, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0);
    }

    private static MotionEvent scrollEvent(long downTime, long eventTime, float horizontal, float vertical) {
        MotionEvent.PointerProperties properties = new MotionEvent.PointerProperties();
        properties.id = 0;
        properties.toolType = MotionEvent.TOOL_TYPE_MOUSE;
        MotionEvent.PointerCoords coordinates = new MotionEvent.PointerCoords();
        coordinates.x = 12f;
        coordinates.y = 18f;
        coordinates.pressure = 1f;
        coordinates.size = 1f;
        coordinates.setAxisValue(MotionEvent.AXIS_HSCROLL, horizontal);
        coordinates.setAxisValue(MotionEvent.AXIS_VSCROLL, vertical);
        return MotionEvent.obtain(downTime, eventTime, MotionEvent.ACTION_SCROLL, 1,
            new MotionEvent.PointerProperties[]{properties}, new MotionEvent.PointerCoords[]{coordinates},
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0);
    }

    private static TerminalView viewWithTranscript(Context context, RecordingOutput output) throws Exception {
        TerminalView view = new TerminalView(context, null);
        TerminalSessionClient client = (TerminalSessionClient) Proxy.newProxyInstance(
            TerminalSessionClient.class.getClassLoader(), new Class<?>[]{TerminalSessionClient.class},
            (proxy, method, args) -> null);
        TerminalSession session = new TerminalSession("/unused", "/", new String[0], new String[0], 100, client);
        TerminalEmulator emulator = new TerminalEmulator(output, 40, 10, 8, 16, 100, client);
        for (int i = 0; i < 40; i++) {
            byte[] line = ("row " + i + "\r\n").getBytes(java.nio.charset.StandardCharsets.UTF_8);
            emulator.append(line, line.length);
        }
        setSessionField(session, "mEmulator", emulator);
        setSessionField(session, "mShellPid", 73104);
        view.mTermSession = session;
        return view;
    }

    @Test
    public void horizontalWheelMustNotScrollVerticalTranscript() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        TerminalView view = viewWithTranscript(context, new RecordingOutput());
        view.mTopRow = -5;

        MotionEvent event = scrollEvent(100L, 101L, 1f, 0f);
        try {
            assertTrue(view.onGenericMotionEvent(event));
        } finally {
            event.recycle();
        }
        assertEquals("a horizontal-only wheel event must not change the vertical viewport", -5, view.mTopRow);
    }

    @Test
    public void middleButtonHoldMustNotPasteAgainOnMove() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        TerminalView view = new TerminalView(context, null);
        RecordingOutput output = new RecordingOutput();
        TerminalSessionClient client = (TerminalSessionClient) Proxy.newProxyInstance(
            TerminalSessionClient.class.getClassLoader(), new Class<?>[]{TerminalSessionClient.class},
            (proxy, method, args) -> null);
        TerminalSession session = new TerminalSession("/unused", "/", new String[0], new String[0], 100, client);
        TerminalEmulator emulator = new TerminalEmulator(output, 40, 10, 8, 16, 100, client);
        setSessionField(session, "mEmulator", emulator);
        setSessionField(session, "mShellPid", 73104);
        view.mTermSession = session;

        ClipboardManager clipboard = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
        clipboard.setPrimaryClip(ClipData.newPlainText("audit", "paste-once"));
        int before = output.writes;
        MotionEvent down = mouseEvent(100L, 101L, MotionEvent.ACTION_DOWN, MotionEvent.BUTTON_TERTIARY);
        MotionEvent move = mouseEvent(100L, 121L, MotionEvent.ACTION_MOVE, MotionEvent.BUTTON_TERTIARY);
        try {
            assertTrue(view.onTouchEvent(down));
            assertTrue(view.onTouchEvent(move));
        } finally {
            down.recycle();
            move.recycle();
        }

        assertEquals("a held middle-button press must paste only once", 1, output.writes - before);
    }

    @Test
    public void verticalWheelStillScrollsThreeRowsInTheAxisDirection() throws Exception {
        TerminalView view = viewWithTranscript(RuntimeEnvironment.getApplication(), new RecordingOutput());
        view.mTopRow = -5;

        MotionEvent up = scrollEvent(200L, 201L, 0f, 1f);
        try {
            assertTrue(view.onGenericMotionEvent(up));
        } finally {
            up.recycle();
        }
        assertEquals("positive vertical wheel input scrolls up three rows", -8, view.mTopRow);

        MotionEvent down = scrollEvent(300L, 301L, 0f, -1f);
        try {
            assertTrue(view.onGenericMotionEvent(down));
        } finally {
            down.recycle();
        }
        assertEquals("negative vertical wheel input scrolls down three rows", -5, view.mTopRow);
    }
}
