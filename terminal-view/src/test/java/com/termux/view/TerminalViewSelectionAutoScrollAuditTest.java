package com.termux.view;

import static org.junit.Assert.assertEquals;

import android.content.Context;

import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalModelFrame;
import com.termux.terminal.TerminalOutput;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;
import com.termux.view.textselection.TextSelectionCursorController;
import com.termux.view.textselection.TextSelectionHandleView;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;

/** Production controller contract: dragging the end handle below the visible window scrolls down. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class TerminalViewSelectionAutoScrollAuditTest {
    private static final class SilentOutput extends TerminalOutput {
        @Override public void write(byte[] data, int offset, int count) { }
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

    private static void setRendererInt(TerminalRenderer renderer, String name, int value) throws Exception {
        Field field = TerminalRenderer.class.getDeclaredField(name);
        field.setAccessible(true);
        field.setInt(renderer, value);
    }

    private static void setRendererFloat(TerminalRenderer renderer, String name, float value) throws Exception {
        Field field = TerminalRenderer.class.getDeclaredField(name);
        field.setAccessible(true);
        field.setFloat(renderer, value);
    }

    private static void setViewFrame(TerminalView view, TerminalRenderFrame frame) throws Exception {
        Field field = TerminalView.class.getDeclaredField("mLastRenderFrame");
        field.setAccessible(true);
        field.set(view, frame);
    }

    private static void setControllerInt(TextSelectionCursorController controller, String name, int value) throws Exception {
        Field field = TextSelectionCursorController.class.getDeclaredField(name);
        field.setAccessible(true);
        field.setInt(controller, value);
    }

    private static TextSelectionHandleView endHandle(TextSelectionCursorController controller) throws Exception {
        Field field = TextSelectionCursorController.class.getDeclaredField("mEndHandle");
        field.setAccessible(true);
        return (TextSelectionHandleView) field.get(controller);
    }

    @Test
    public void draggingEndHandlePastBottomAdvancesViewport() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        TerminalView view = new TerminalView(context, null);
        view.setTextSize(20);
        setRendererFloat(view.mRenderer, "mFontWidth", 10f);
        setRendererInt(view.mRenderer, "mFontLineSpacing", 20);
        setRendererInt(view.mRenderer, "mFontLineSpacingAndAscent", 4);

        TerminalSessionClient client = (TerminalSessionClient) Proxy.newProxyInstance(
            TerminalSessionClient.class.getClassLoader(), new Class<?>[]{TerminalSessionClient.class},
            (proxy, method, args) -> null);
        TerminalSession session = new TerminalSession("/unused", "/", new String[0], new String[0], 100, client);
        TerminalEmulator emulator = new TerminalEmulator(new SilentOutput(), 40, 4, 8, 16, 100, client);
        for (int i = 0; i < 40; i++) {
            byte[] line = ("row " + i + "\r\n").getBytes(StandardCharsets.UTF_8);
            emulator.append(line, line.length);
        }
        setSessionField(session, "mEmulator", emulator);
        setSessionField(session, "mShellPid", 73104);
        view.mTermSession = session;
        view.mTopRow = -5;
        TerminalModelFrame model = new TerminalModelFrame(emulator, -5,
            emulator.getScreen().getAndClearDirtyRowBits(), 0);
        setViewFrame(view, new TerminalRenderFrame(model, -1, -3, -1, -2));

        TextSelectionCursorController controller = new TextSelectionCursorController(view);
        setControllerInt(controller, "mSelX1", 1);
        setControllerInt(controller, "mSelY1", -3);
        setControllerInt(controller, "mSelX2", 1);
        setControllerInt(controller, "mSelY2", -2);
        // y=200 maps past the last captured row; the controller clamps it to endRow-1.
        controller.updatePosition(endHandle(controller), 30, 200);

        assertEquals("one downward edge drag must advance the scroll target by one row", -4, view.mTopRow);
    }
}
