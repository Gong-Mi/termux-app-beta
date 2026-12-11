package com.termux.shared.net.socket.local;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.ContextWrapper;

import com.termux.shared.errors.Error;
import com.termux.shared.errors.Errno;
import com.termux.shared.shell.am.AmSocketServer;
import com.termux.shared.shell.am.AmSocketServerRunConfig;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

import java.util.ArrayList;
import java.util.List;

/**
 * A failed am command must send only its error response, even when that socket write fails.
 * The test replaces socket I/O but exercises the real processAmClient and sendResultToClient.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class AmSocketServerWriteFailureTest {

    private static final ILocalSocketManager NO_OP_SOCKET_CLIENT = new ILocalSocketManager() {
        @Override
        public Thread.UncaughtExceptionHandler getLocalSocketManagerClientThreadUEH(LocalSocketManager manager) {
            return null;
        }

        @Override
        public void onError(LocalSocketManager manager, LocalClientSocket clientSocket, Error error) { }

        @Override
        public void onDisallowedClientConnected(LocalSocketManager manager, LocalClientSocket clientSocket, Error error) { }

        @Override
        public void onClientAccepted(LocalSocketManager manager, LocalClientSocket clientSocket) { }
    };

    private static final class RecordingManager extends LocalSocketManager {
        final Context contextWithNullApplication;
        final List<Error> errors = new ArrayList<>();

        RecordingManager(Context context, AmSocketServerRunConfig config) {
            super(context, config);
            contextWithNullApplication = new ContextWrapper(context) {
                @Override
                public Context getApplicationContext() {
                    return null;
                }
            };
        }

        @Override
        public Context getContext() {
            // Am's constructor rejects a null application. This deterministically drives the
            // real runAmCommand error path without invoking Android activity-manager services.
            return contextWithNullApplication;
        }

        @Override
        public void onError(LocalClientSocket clientSocket, Error error) {
            errors.add(error);
        }
    }

    private static final class FailingWriteClientSocket extends LocalClientSocket {
        final List<String> responses = new ArrayList<>();

        FailingWriteClientSocket(LocalSocketManager manager) {
            super(manager, 17, new PeerCred());
        }

        @Override
        public Error readDataOnInputStream(StringBuilder data, boolean closeStreamOnFinish) {
            // An empty command reaches Am's constructor; runAmCommand catches its expected error.
            return null;
        }

        @Override
        public Error sendDataToOutputStream(String data, boolean closeStreamOnFinish) {
            responses.add(data);
            return new Error(Errno.ERRNO_FAILED.getCode(), "simulated socket write failure");
        }
    }

    @Test
    public void failedErrorResponseDoesNotFallThroughToSuccessResponse() {
        Context context = RuntimeEnvironment.getApplication();
        AmSocketServerRunConfig config = new AmSocketServerRunConfig("test", String.valueOf((char) 0) + "am-test",
            NO_OP_SOCKET_CLIENT);
        RecordingManager manager = new RecordingManager(context, config);
        FailingWriteClientSocket client = new FailingWriteClientSocket(manager);

        AmSocketServer.processAmClient(manager, client);

        assertEquals("the am command failure must attempt one error response", 1, client.responses.size());
        assertTrue("the only response must carry the error exit code", client.responses.get(0).startsWith("1\0"));
        assertEquals("the failed socket write must be reported once", 1, manager.errors.size());
    }
}
