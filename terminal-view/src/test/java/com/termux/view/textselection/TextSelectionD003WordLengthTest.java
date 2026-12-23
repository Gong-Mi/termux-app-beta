package com.termux.view.textselection;

import static org.junit.Assert.assertEquals;

import android.content.Context;
import android.view.MotionEvent;

import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalOutput;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;
import com.termux.view.TerminalRenderer;
import com.termux.view.TerminalRenderFrame;
import com.termux.view.TerminalView;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;

/**
 * D-003 regression: the no-first-frame word-selection fallback in
 * TextSelectionCursorController#setInitialTextSelectionPosition must size the
 * selection by terminal display columns, not UTF-16 code units.
 *
 * Drives the production entry point (setInitialTextSelectionPosition with a real
 * MotionEvent through a real TerminalView) so the assertion is about the shipped
 * code path, not a mirror of it.
 *
 * Independent expectation: a long press on a CJK word selects exactly the
 * display columns the word occupies. Three BMP CJK chars occupy 6 columns and
 * have String.length()==3; the pre-fix fallback selected [0,2] and left half
 * the word unselected.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class TextSelectionD003WordLengthTest {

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

    private static void setRendererFloat(TerminalRenderer renderer, String name, float value) throws Exception {
        Field field = TerminalRenderer.class.getDeclaredField(name);
        field.setAccessible(true);
        field.setFloat(renderer, value);
    }

    private static void setRendererInt(TerminalRenderer renderer, String name, int value) throws Exception {
        Field field = TerminalRenderer.class.getDeclaredField(name);
        field.setAccessible(true);
        field.setInt(renderer, value);
    }

    private static void setViewFrame(TerminalView view, TerminalRenderFrame frame) throws Exception {
        Field field = TerminalView.class.getDeclaredField("mLastRenderFrame");
        field.setAccessible(true);
        field.set(view, frame);
    }

    private static int controllerInt(TextSelectionCursorController controller, String name) throws Exception {
        Field field = TextSelectionCursorController.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.getInt(controller);
    }

    /** Real TerminalView bound to an emulator holding `line`; no render frame is published. */
    private static TerminalView viewWith(String line, TerminalSession[] sessionOut) throws Exception {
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
        TerminalEmulator emulator = new TerminalEmulator(new SilentOutput(), 10, 3, 13, 15, 6, client);
        byte[] input = line.getBytes(StandardCharsets.UTF_8);
        emulator.append(input, input.length);
        setSessionField(session, "mEmulator", emulator);
        setSessionField(session, "mShellPid", 73104);
        view.mTermSession = session;
        setViewFrame(view, null); // force the no-frame fallback branch
        if (sessionOut != null) sessionOut[0] = session;
        return view;
    }

    private static MotionEvent downAt(float x, float y) {
        return MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, x, y, 0);
    }

    @Test
    public void cjkWordFallbackSelectsFullDisplayWidth() throws Exception {
        TerminalSession[] holder = new TerminalSession[1];
        TerminalView view = viewWith("中中文", holder);

        String word = holder[0].getWordAtLocation(1, 0);
        assertEquals("precondition: word is the 3-char CJK run", "中中文", word);
        assertEquals("precondition: UTF-16 length is 3, not the 6 display columns", 3, word.length());

        TextSelectionCursorController controller = new TextSelectionCursorController(view);
        controller.setInitialTextSelectionPosition(downAt(15f, 10f)); // column 1, row 0

        assertEquals("fallback must start at column 0", 0, controllerInt(controller, "mSelX1"));
        assertEquals("fallback must select all 6 display columns of 中中文 (x2=5)", 5,
            controllerInt(controller, "mSelX2"));
    }

    @Test
    public void asciiControlStillSelectsWholeWord() throws Exception {
        TerminalView view = viewWith("hello world", null);

        TextSelectionCursorController controller = new TextSelectionCursorController(view);
        controller.setInitialTextSelectionPosition(downAt(25f, 10f)); // column 2 inside "hello"

        assertEquals("control: ASCII word of length 5 selects [0,4]", 4, controllerInt(controller, "mSelX2"));
    }
}
