package com.termux.view;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalModelFrame;
import com.termux.terminal.TerminalOutput;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowView;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;

/**
 * Regression test: {@link TerminalView#onScreenUpdated(boolean)} must not trigger a
 * redundant second {@code invalidate()} when the latest frame has already been consumed
 * and drawn and the viewport has not moved, while still invalidating when a frame is
 * pending in the mailbox or the viewport shifts.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class TerminalViewScreenUpdateInvalidationTest {

    private static TerminalEmulator newEmulator(TerminalSessionClient client) {
        TerminalOutput output = new TerminalOutput() {
            @Override public void write(byte[] data, int offset, int count) { }
            @Override public void titleChanged(String oldTitle, String newTitle) { }
            @Override public void onCopyTextToClipboard(String text) { }
            @Override public void onPasteTextFromClipboard() { }
            @Override public void onBell() { }
            @Override public void onColorsChanged() { }
        };
        return new TerminalEmulator(output, 40, 10, 8, 16, 100, client);
    }

    private static TerminalSession newSessionWithEmulator(TerminalEmulator emulator, TerminalSessionClient client) throws Exception {
        TerminalSession session = new TerminalSession("/unused", "/", new String[0], new String[0], 100, client);
        Field ef = TerminalSession.class.getDeclaredField("mEmulator");
        ef.setAccessible(true);
        ef.set(session, emulator);
        return session;
    }

    private static void setViewField(TerminalView view, String name, Object value) throws Exception {
        Field f = TerminalView.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(view, value);
    }

    @Test
    public void onScreenUpdatedSkipsRedundantInvalidateWhenAlreadyDrawn() throws Exception {
        TerminalView view = new TerminalView(RuntimeEnvironment.getApplication(), null);
        ShadowView shadowView = Shadows.shadowOf(view);
        TerminalSessionClient client = (TerminalSessionClient) Proxy.newProxyInstance(
            TerminalSessionClient.class.getClassLoader(),
            new Class<?>[]{TerminalSessionClient.class},
            (p, m, a) -> null);
        TerminalEmulator emulator = newEmulator(client);
        TerminalSession session = newSessionWithEmulator(emulator, client);
        TerminalModelFrame model = new TerminalModelFrame(emulator, 0, null, 0);
        TerminalRenderFrame rendered = new TerminalRenderFrame(model, 0, 0, -1, -1);
        TerminalRenderMailbox<TerminalModelFrame> mailbox = new TerminalRenderMailbox<>(new RenderFrameMetrics());

        setViewField(view, "mTermSession", session);
        setViewField(view, "mTopRow", 0);
        setViewField(view, "mLastModelFrame", model);
        setViewField(view, "mLastRenderedFrame", rendered);
        setViewField(view, "mRenderMailbox", mailbox);

        // Frame already consumed (mailbox empty), viewport unchanged -> no redundant invalidate.
        shadowView.clearWasInvalidated();
        view.onScreenUpdated(false);
        assertFalse("already-drawn frame with unchanged viewport must not re-invalidate", shadowView.wasInvalidated());

        // Unconsumed frame waiting in mailbox -> must invalidate.
        mailbox.publish(model);
        shadowView.clearWasInvalidated();
        view.onScreenUpdated(false);
        assertTrue("pending mailbox frame must trigger invalidate", shadowView.wasInvalidated());

        // Consume mailbox again, then move viewport -> must invalidate.
        mailbox.acquireLatest();
        setViewField(view, "mTopRow", -2);
        shadowView.clearWasInvalidated();
        view.onScreenUpdated(false);
        assertTrue("viewport change must trigger invalidate", shadowView.wasInvalidated());
    }
}
