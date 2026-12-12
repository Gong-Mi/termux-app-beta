package com.termux.app;

import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertEquals;

import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalFrameSink;
import com.termux.terminal.TerminalModelFrame;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;
import com.termux.view.TerminalView;

import java.lang.reflect.Proxy;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.annotation.Config;

/**
 * Ownership of the service-side session client when two TermuxActivity instances overlap.
 *
 * A finishing activity can receive onDestroy() only after a newer activity has already bound
 * and attached its own client (the user relaunches while the old instance is still finishing).
 * The old instance must then leave the newer client alone.
 */
@RunWith(RobolectricTestRunner.class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = 28, manifest = Config.NONE)
public class TermuxActivityClientOwnershipTest {

    @Test
    public void lateDestroyOfTheOldActivityKeepsTheNewerActivitysClient() throws Exception {
        TermuxService service = Robolectric.buildService(TermuxService.class).get();
        TermuxActivityFixtures.installShellManager(service, service);

        TermuxActivity oldActivity = Robolectric.buildActivity(TermuxActivity.class).get();
        TermuxActivityFixtures.installFragmentController(oldActivity);
        oldActivity.mTermuxService = service;
        Object oldClient = TermuxActivityFixtures.newActivitySessionClient(oldActivity);
        TermuxActivityFixtures.setField(oldActivity, "mTermuxTerminalSessionActivityClient", oldClient);

        TermuxActivity newActivity = Robolectric.buildActivity(TermuxActivity.class).get();
        TermuxActivityFixtures.installFragmentController(newActivity);
        newActivity.mTermuxService = service;
        Object newClient = TermuxActivityFixtures.newActivitySessionClient(newActivity);
        TermuxActivityFixtures.setField(newActivity, "mTermuxTerminalSessionActivityClient", newClient);

        // The old activity attached first; the newer one attached after it.
        TermuxActivityFixtures.attachSessionClient(service, oldClient);
        TermuxActivityFixtures.attachSessionClient(service, newClient);

        TerminalSessionClient client = (TerminalSessionClient) Proxy.newProxyInstance(
            TerminalSessionClient.class.getClassLoader(), new Class<?>[]{TerminalSessionClient.class},
            (proxy, method, args) -> null);
        TerminalSession session = new TerminalSession("/unused", "/", new String[0], new String[0], 100, client);
        TerminalEmulator em = new TerminalEmulator(session, 40, 4, 8, 16, 100, client);
        TermuxActivityFixtures.setField(session, "mEmulator", em);
        oldActivity.mTerminalView = new TerminalView(oldActivity, null);
        newActivity.mTerminalView = new TerminalView(newActivity, null);
        oldActivity.mTerminalView.attachSession(session);
        newActivity.mTerminalView.attachSession(session);

        // The old activity is destroyed only now, after the newer activity attached.
        oldActivity.onDestroy();

        assertSame("a late onDestroy() of an old activity must not detach the newer activity's client",
            newClient, TermuxActivityFixtures.getField(service, "mTermuxSessionActivityClient"));

        TerminalFrameSink current = (TerminalFrameSink) TermuxActivityFixtures.getField(session, "mFrameSink");
        current.publishFrame(new TerminalModelFrame(em, 0, null, 0));
        assertEquals("late destroy must preserve the new frame route", 1, newActivity.mTerminalView.getPublishedFrameCount());
        assertEquals(0, oldActivity.mTerminalView.getPublishedFrameCount());
        newActivity.onDestroy();
        current.publishFrame(new TerminalModelFrame(em, 0, null, 0));
        assertEquals("the owner must retire its own route", 1, newActivity.mTerminalView.getPublishedFrameCount());

        assertNull("the activity that owns the client must still detach it on destroy",
            TermuxActivityFixtures.getField(service, "mTermuxSessionActivityClient"));
    }
}
