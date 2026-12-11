package com.termux.app;

import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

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

        // The old activity is destroyed only now, after the newer activity attached.
        oldActivity.onDestroy();

        assertSame("a late onDestroy() of an old activity must not detach the newer activity's client",
            newClient, TermuxActivityFixtures.getField(service, "mTermuxSessionActivityClient"));

        newActivity.onDestroy();

        assertNull("the activity that owns the client must still detach it on destroy",
            TermuxActivityFixtures.getField(service, "mTermuxSessionActivityClient"));
    }
}
