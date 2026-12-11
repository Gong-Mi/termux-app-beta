package com.termux.view;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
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
import java.util.ArrayList;

/**
 * Middle-clicking with a non-null ClipData whose item list is empty must neither throw nor paste.
 * Public ClipData constructors require an item, so reflection recreates the zero-item state that
 * some OEM clipboard implementations can return. This test does not create an Activity.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class TerminalViewMiddleClickEmptyClipTest {

    private static final class RecordingOutput extends TerminalOutput {
        int writeCalls;

        @Override public void write(byte[] data, int offset, int count) { writeCalls++; }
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

    @Test
    public void middleClickWithEmptyPrimaryClipDoesNotThrowOrPaste() throws Exception {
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

        ClipData emptyClip = new ClipData("empty-test", new String[]{"text/plain"}, new ClipData.Item("seed"));
        Field itemsField = ClipData.class.getDeclaredField("mItems");
        itemsField.setAccessible(true);
        itemsField.set(emptyClip, new ArrayList<ClipData.Item>());

        ClipboardManager clipboard = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
        clipboard.setPrimaryClip(emptyClip);
        ClipData storedClip = clipboard.getPrimaryClip();
        assertNotNull("the primary clip fixture must be non-null", storedClip);
        assertEquals("the primary clip fixture must contain zero items", 0, storedClip.getItemCount());

        int writesBeforeTouch = output.writeCalls;
        MotionEvent.PointerProperties properties = new MotionEvent.PointerProperties();
        properties.id = 0;
        properties.toolType = MotionEvent.TOOL_TYPE_MOUSE;
        MotionEvent.PointerCoords coordinates = new MotionEvent.PointerCoords();
        coordinates.x = 12f;
        coordinates.y = 18f;
        coordinates.pressure = 1f;
        coordinates.size = 1f;
        MotionEvent event = MotionEvent.obtain(100L, 101L, MotionEvent.ACTION_DOWN, 1,
            new MotionEvent.PointerProperties[]{properties}, new MotionEvent.PointerCoords[]{coordinates},
            0, MotionEvent.BUTTON_TERTIARY, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0);
        try {
            assertTrue("TerminalView consumes the mouse event", view.onTouchEvent(event));
        } finally {
            event.recycle();
        }

        assertEquals("an empty clip must not be pasted into the terminal session", writesBeforeTouch,
            output.writeCalls);
    }
}
