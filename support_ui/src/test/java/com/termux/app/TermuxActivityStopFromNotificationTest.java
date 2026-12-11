package com.termux.app;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.annotation.Config;

/**
 * The user tapped "Exit" in the Termux notification while this activity was in the background.
 * The activity's binding keeps the service alive, so a bound activity must finish instead of
 * continuing to attach and showing a session-less screen. Both callbacks that can observe a
 * stopping service are covered: onStart() for a live activity and onServiceConnected() for a
 * recreated one.
 *
 * Neither test runs onCreate(); the fixtures are a bare activity plus a bare service whose
 * stop flag is set, which is the state these callbacks read.
 */
@RunWith(RobolectricTestRunner.class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = 28, manifest = Config.NONE)
public class TermuxActivityStopFromNotificationTest {

    private static TermuxService stoppingService() throws Exception {
        TermuxService service = Robolectric.buildService(TermuxService.class).get();
        TermuxActivityFixtures.setField(service, "mWantsToStop", true);
        return service;
    }

    @Test
    public void onStartFinishesBeforeTouchingTheRestWhenTheServiceWantsToStop() throws Exception {
        TermuxService service = stoppingService();
        TermuxActivity activity = Robolectric.buildActivity(TermuxActivity.class).get();
        TermuxActivityFixtures.installFragmentController(activity);
        activity.mTermuxService = service;

        RuntimeException afterEarlyReturn = null;
        try {
            activity.onStart();
        } catch (RuntimeException e) {
            afterEarlyReturn = e;
        }

        assertNull("onStart must return before touching the rest of the activity", afterEarlyReturn);
        assertTrue("an activity bound to a stopping service must finish", activity.isFinishing());
        assertFalse("onStart must return before marking the activity visible",
            (Boolean) TermuxActivityFixtures.getField(activity, "mIsVisible"));
    }

    @Test
    public void serviceConnectedToStoppingServiceFinishesWithoutAttaching() throws Exception {
        TermuxService service = stoppingService();
        TermuxActivity activity = Robolectric.buildActivity(TermuxActivity.class).get();
        TermuxActivityFixtures.setField(activity, "mTermuxTerminalSessionActivityClient",
            TermuxActivityFixtures.newActivitySessionClient(activity));

        RuntimeException afterEarlyReturn = null;
        try {
            activity.onServiceConnected(null, service.new LocalBinder());
        } catch (RuntimeException e) {
            afterEarlyReturn = e;
        }

        assertNull("onServiceConnected must return before touching the rest of the activity",
            afterEarlyReturn);
        assertTrue("an activity connected to a stopping service must finish", activity.isFinishing());
        assertNull("no activity client may be attached to a service that is stopping",
            TermuxActivityFixtures.getField(service, "mTermuxSessionActivityClient"));
    }
}
