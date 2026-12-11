package com.termux.app;

import static org.junit.Assert.assertEquals;

import android.app.Activity;

import com.termux.app.terminal.TermuxTerminalViewClient;
import com.termux.view.TerminalView;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.TimeUnit;

/**
 * onStop() cancels the delayed "show soft keyboard" request, so a keyboard requested on focus
 * cannot pop up after the activity has stopped.
 *
 * The runnable is the client's own cached one, replaced only to count executions. It is posted
 * on the real view while that view is attached to a window, so the production removeCallbacks()
 * has to take it back from the main looper.
 */
@RunWith(RobolectricTestRunner.class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = 28, manifest = Config.NONE)
public class TermuxTerminalViewClientStopTest {

    private static TerminalView attachedView() {
        Activity host = Robolectric.buildActivity(Activity.class).setup().get();
        TerminalView view = new TerminalView(host, null);
        host.setContentView(view);
        return view;
    }

    private static int[] countExecutionsOf(TermuxTerminalViewClient client) throws Exception {
        int[] executions = {0};
        Field field = TermuxTerminalViewClient.class.getDeclaredField("mShowSoftKeyboardRunnable");
        field.setAccessible(true);
        field.set(client, (Runnable) () -> executions[0]++);
        return executions;
    }

    private static void postKeyboardRequest(TermuxActivity activity, TermuxTerminalViewClient client)
        throws Exception {
        Method getter = TermuxTerminalViewClient.class.getDeclaredMethod("getShowSoftKeyboardRunnable");
        getter.setAccessible(true);
        activity.getTerminalView().postDelayed((Runnable) getter.invoke(client), 300);
    }

    @Test
    public void delayedKeyboardRequestDoesNotRunAfterStop() throws Exception {
        TermuxActivity activity = Robolectric.buildActivity(TermuxActivity.class).get();
        activity.mTerminalView = attachedView();
        TermuxTerminalViewClient client = new TermuxTerminalViewClient(activity, null);
        int[] executions = countExecutionsOf(client);

        postKeyboardRequest(activity, client);
        client.onStop();
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS);

        assertEquals("the delayed keyboard request must not run after onStop()", 0, executions[0]);
    }

    @Test
    public void delayedKeyboardRequestRunsWhenTheActivityIsNotStopped() throws Exception {
        TermuxActivity activity = Robolectric.buildActivity(TermuxActivity.class).get();
        activity.mTerminalView = attachedView();
        TermuxTerminalViewClient client = new TermuxTerminalViewClient(activity, null);
        int[] executions = countExecutionsOf(client);

        postKeyboardRequest(activity, client);
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS);

        assertEquals("control: without onStop() the same request must run", 1, executions[0]);
    }
}
