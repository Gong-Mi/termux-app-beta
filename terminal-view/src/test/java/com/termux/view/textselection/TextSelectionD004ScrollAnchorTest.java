package com.termux.view.textselection;

import static org.junit.Assert.assertEquals;

import android.content.Context;
import android.view.MotionEvent;

import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalModelFrame;
import com.termux.terminal.TerminalOutput;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;
import com.termux.view.TerminalRenderFrame;
import com.termux.view.TerminalRenderMailbox;
import com.termux.view.TerminalView;
import com.termux.view.RenderFrameMetrics;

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
 * D-004 regression: while a text selection is active, terminal output that scrolls the
 * transcript must keep the ActionMode anchor viewport in step with the rows the user
 * selected.
 *
 * Mechanism under test: TerminalView#onScreenUpdated, when selecting, shifts
 * mTopRow by rowShift and calls decrementYTextSelectionCursors(rowShift) so mSelY1/mSelY2
 * keep pointing at the same text. TextSelectionCursorController#onGetContentRect computes
 * the anchor from mSelectionRenderedTopRow, which is only refreshed on selection start
 * and drag - not on the output-driven shift. The anchor then sits rowShift rows away
 * from the highlighted selection.
 *
 * Independent expectation: after onScreenUpdated applies an N-row output shift during
 * an active selection, the controller's anchor viewport must equal the view's current
 * rendered viewport top row.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class TextSelectionD004ScrollAnchorTest {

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

    private static void setRendererFloat(TerminalView view, String name, float value) throws Exception {
        Field field = view.mRenderer.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.setFloat(view.mRenderer, value);
    }

    private static void setRendererInt(TerminalView view, String name, int value) throws Exception {
        Field field = view.mRenderer.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.setInt(view.mRenderer, value);
    }

    private static void setViewField(TerminalView view, String name, Object value) throws Exception {
        Field field = TerminalView.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(view, value);
    }

    private static int controllerInt(Object controller, String name) throws Exception {
        Field field = controller.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.getInt(controller);
    }

    private static TerminalView viewWithSelection(TerminalEmulator emulator, TerminalSession session,
                                                  int tapColumn) throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        TerminalView view = new TerminalView(context, null);
        view.setTextSize(20);
        setRendererFloat(view, "mFontWidth", 10f);
        setRendererInt(view, "mFontLineSpacing", 20);
        setRendererInt(view, "mFontLineSpacingAndAscent", 4);
        view.mTermSession = session;
        setViewField(view, "mTopRow", 0);
        setViewField(view, "mLastModelFrame", new TerminalModelFrame(emulator, 0, null, 0));
        setViewField(view, "mRenderMailbox", new TerminalRenderMailbox<>(new RenderFrameMetrics()));

        TextSelectionCursorController controller = new TextSelectionCursorController(view);
        controller.setInitialTextSelectionPosition(MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN,
            tapColumn * 10f + 5f, 10f, 0));
        // Mark the selection active the way show() does, so onScreenUpdated takes the
        // isSelectingText() branch.
        Field active = TextSelectionCursorController.class.getDeclaredField("mIsSelectingText");
        active.setAccessible(true);
        active.setBoolean(controller, true);
        setViewField(view, "mTextSelectionCursorController", controller);
        // Same as the live app: onScreenUpdated has been running since the session started, so
        // the scroll watermark already reflects the existing transcript before selection begins.
        setViewField(view, "mLastAppliedScrollRows", (long) session.getCumulativeScrollRows());
        return view;
    }

    @Test
    public void outputScrollKeepsAnchorViewportInStepWithSelection() throws Exception {
        TerminalSessionClient client = (TerminalSessionClient) Proxy.newProxyInstance(
            TerminalSessionClient.class.getClassLoader(), new Class<?>[]{TerminalSessionClient.class},
            (proxy, method, args) -> null);
        TerminalEmulator emulator = new TerminalEmulator(new SilentOutput(), 40, 4, 8, 16, 100, client);
        for (int i = 0; i < 40; i++) {
            byte[] line = ("row " + i + "\r\n").getBytes(StandardCharsets.UTF_8);
            emulator.append(line, line.length);
        }
        TerminalSession session = new TerminalSession("/unused", "/", new String[0], new String[0], 100, client);
        setSessionField(session, "mEmulator", emulator);
        setSessionField(session, "mShellPid", 73104);

        TerminalView view = viewWithSelection(emulator, session, 0);
        TextSelectionCursorController controller = (TextSelectionCursorController)
            field(view, "mTextSelectionCursorController");
        int anchorBefore = controllerInt(controller, "mSelectionRenderedTopRow");
        int selY1Before = controllerInt(controller, "mSelY1");
        long cumulativeBefore = session.getCumulativeScrollRows();
        assertEquals("precondition: selection starts at the live viewport", view.getRenderedViewportTopRow(), anchorBefore);

        // Output N new rows while selecting. The emulator's cumulative scroll advances by N;
        // onScreenUpdated must shift mTopRow and the selection rows together.
        final int n = 3;
        for (int i = 0; i < n; i++) {
            byte[] line = ("more " + i + "\r\n").getBytes(StandardCharsets.UTF_8);
            emulator.append(line, line.length);
        }
        assertEquals("precondition: emulator scrolled exactly n rows", n,
            session.getCumulativeScrollRows() - cumulativeBefore);

        view.onScreenUpdated();

        assertEquals("selection rows must follow the scrolled text (shifted by n)", selY1Before - n,
            controllerInt(controller, "mSelY1"));
        assertEquals("ActionMode anchor viewport must match the view's current rendered viewport after output scroll",
            view.getRenderedViewportTopRow(), controllerInt(controller, "mSelectionRenderedTopRow"));
    }

    private static Object field(Object target, String name) throws Exception {
        for (Class<?> type = target.getClass(); type != null; type = type.getSuperclass()) {
            try {
                Field f = type.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(target);
            } catch (NoSuchFieldException next) { }
        }
        throw new NoSuchFieldException(name);
    }
}
