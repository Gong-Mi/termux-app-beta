package com.termux.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.PendingIntent;
import android.content.Intent;
import android.os.Bundle;

import com.termux.shared.shell.command.ExecutionCommand;
import com.termux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_SERVICE;
import com.termux.shared.termux.shell.command.runner.terminal.TermuxSession;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.annotation.Config;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * With no Activity client attached, the service-side TerminalSessionClient owns completion of a
 * plugin foreground session. onSessionFinished must remove/finish it so the real result sender
 * delivers exactly one PendingIntent result. The session has no PTY: its process is already in the
 * terminal state, while ExecutionCommand and TermuxSession use their production state transitions.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class TermuxSessionResultAfterActivityDetachTest {

    private static TermuxSession newFinishedPluginSession(TermuxService service,
            ExecutionCommand command) throws Exception {
        TerminalSessionClient callback = service.getTermuxTerminalSessionClient();
        TerminalSession terminal = new TerminalSession(
            "/unused", "/", new String[0], new String[0], 100, callback);
        Constructor<TermuxSession> constructor = TermuxSession.class.getDeclaredConstructor(
            TerminalSession.class, ExecutionCommand.class, TermuxSession.TermuxSessionClient.class,
            boolean.class);
        constructor.setAccessible(true);
        return constructor.newInstance(terminal, command, service, false);
    }

    @SuppressWarnings("unchecked")
    private static List<Intent> resultBroadcasts() throws Exception {
        Object activityThread = RuntimeEnvironment.getActivityThread();
        Object instrumentation = activityThread.getClass().getMethod("getInstrumentation").invoke(activityThread);
        Object shadow = Shadow.extract(instrumentation);
        Method getBroadcasts = shadow.getClass().getDeclaredMethod("getBroadcastIntents");
        getBroadcasts.setAccessible(true);
        List<Intent> result = new ArrayList<>();
        for (Intent intent : (List<Intent>) getBroadcasts.invoke(shadow)) {
            if ("com.termux.test.PLUGIN_RESULT".equals(intent.getAction())) result.add(intent);
        }
        return result;
    }

    @Test
    public void serviceClientDeliversPluginResultOnceAfterActivityDetach() throws Exception {
        TermuxService service = Robolectric.buildService(TermuxService.class).create().get();
        service.getTermuxSessions().clear();
        try {
            PendingIntent resultReceiver = PendingIntent.getBroadcast(
                RuntimeEnvironment.getApplication(), 731,
                new Intent("com.termux.test.PLUGIN_RESULT"), PendingIntent.FLAG_UPDATE_CURRENT);
            ExecutionCommand command = new ExecutionCommand(731);
            command.isPluginExecutionCommand = true;
            command.resultConfig.resultPendingIntent = resultReceiver;
            assertTrue("fixture: command must enter EXECUTING",
                command.setState(ExecutionCommand.ExecutionState.EXECUTING));

            TermuxSession termuxSession = newFinishedPluginSession(service, command);
            TerminalSession terminal = termuxSession.getTerminalSession();
            service.getTermuxSessions().add(termuxSession);
            service.unsetTermuxTerminalSessionClient();

            TerminalSessionClient serviceCallback = service.getTermuxTerminalSessionClient();
            serviceCallback.onSessionFinished(terminal);

            List<Intent> sent = resultBroadcasts();
            assertEquals("detached service callback must deliver exactly one result", 1, sent.size());
            Bundle result = sent.get(0).getBundleExtra(TERMUX_SERVICE.EXTRA_PLUGIN_RESULT_BUNDLE);
            assertNotNull("result bundle missing; intent=" + sent.get(0).toString()
                + "; extras=" + (sent.get(0).getExtras() == null ? null : sent.get(0).getExtras().keySet())
                + "; expectedKey=" + TERMUX_SERVICE.EXTRA_PLUGIN_RESULT_BUNDLE, result);
            assertEquals("child exit code must survive the result chain", 0,
                result.getInt(TERMUX_SERVICE.EXTRA_PLUGIN_RESULT_BUNDLE_EXIT_CODE, -1));
            assertTrue("command must reach SUCCESS", command.isSuccessful());
            assertTrue("finished session must be removed", service.isTermuxSessionsEmpty());

            serviceCallback.onSessionFinished(terminal);
            assertEquals("duplicate completion must not send another result", 1,
                resultBroadcasts().size());
        } finally {
            service.getTermuxSessions().clear();
        }
    }
}
