package com.termux.terminal;

import junit.framework.TestCase;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;

/** Snapshot getters must not hide live input modes or colors behind a pending/unconsumed frame. */
public class TerminalSessionLiveStateTest extends TestCase {
    private TerminalSession session;
    private TerminalEmulator emulator;

    @Override
    protected void setUp() throws Exception {
        TerminalSessionClient client = (TerminalSessionClient) Proxy.newProxyInstance(
            TerminalSessionClient.class.getClassLoader(), new Class<?>[]{TerminalSessionClient.class},
            (proxy, method, args) -> null);
        session = new TerminalSession("/unused", "/unused", new String[0], new String[0], null, client);
        emulator = new TerminalEmulator(session, 20, 4, 8, 16, null, client);
        session.mEmulator = emulator;
    }

    private void setStaleLatestFrame() throws Exception {
        TerminalModelFrame stale = new TerminalModelFrame(emulator, 0, null, 0);
        Field latest = TerminalSession.class.getDeclaredField("mLatestFrame");
        latest.setAccessible(true);
        latest.set(session, stale);
    }

    private void append(String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        emulator.append(bytes, bytes.length);
    }

    public void testKeyboardAndInputModesReadLiveEmulatorWhenLatestFrameIsStale() throws Exception {
        setStaleLatestFrame();
        assertFalse(session.isCursorKeysApplicationMode());
        assertFalse(session.isKeypadApplicationMode());
        assertFalse(session.isMouseTrackingActive());

        append("\033[?1h\033=");
        assertTrue("cursor keys must follow the live emulator after a pending frame was skipped",
            session.isCursorKeysApplicationMode());
        assertTrue("keypad mode must follow the live emulator after a pending frame was skipped",
            session.isKeypadApplicationMode());

        append("\033[?1000h\033[?1049h\033[?25l");
        assertTrue("mouse tracking must follow the live emulator", session.isMouseTrackingActive());
        assertTrue("alternate buffer flag must follow the live emulator", session.isAlternateBufferActive());
        assertFalse("cursor visibility must follow the live emulator", session.isCursorEnabled());
    }

    public void testColorsReadLiveEmulatorWhenLatestFrameIsStale() throws Exception {
        setStaleLatestFrame();
        int before = session.getCurrentColors()[TextStyle.COLOR_INDEX_BACKGROUND];

        append("\033]11;#123456\007");
        int live = emulator.mColors.mCurrentColors[TextStyle.COLOR_INDEX_BACKGROUND];
        assertFalse("fixture must change the background color", live == before);
        assertEquals("color callback reads must see the live palette, not the stale frame palette",
            live, session.getCurrentColors()[TextStyle.COLOR_INDEX_BACKGROUND]);
    }
}
