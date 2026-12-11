package com.termux.shared.net.socket.local;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;

import android.content.Context;

import com.termux.shared.errors.Error;
import com.termux.shared.shell.am.AmSocketServerRunConfig;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Closing the request reader must leave the duplex response channel owned by the socket open.
 * The ART probe covers real descriptors; this JVM test isolates the stream-close contract.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class LocalClientSocketInputCloseTest {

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

    @Test
    public void closingRequestInputStillAllowsResponseWrite() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        AmSocketServerRunConfig config = new AmSocketServerRunConfig("test", "\0input-close-test",
            NO_OP_SOCKET_CLIENT);
        LocalSocketManager manager = new LocalSocketManager(context, config);
        SimulatedClientSocket client = new SimulatedClientSocket(manager, "am-command");
        StringBuilder request = new StringBuilder();

        assertNull(client.readDataOnInputStream(request, true));
        assertEquals("am-command", request.toString());
        assertFalse("closing the input stream must not close its duplex socket", client.socketClosed);
        assertEquals("input close must retain the socket descriptor", 17, client.getFD());

        assertNull(client.sendDataToOutputStream("0\0stdout\0stderr\0", false));
        assertEquals("0\0stdout\0stderr\0", client.sentBytes.toString(StandardCharsets.UTF_8.name()));
    }

    private static final class SimulatedClientSocket extends LocalClientSocket {
        private final byte[] requestBytes;
        private int requestOffset;
        private final ByteArrayOutputStream sentBytes = new ByteArrayOutputStream();
        private boolean socketClosed;

        SimulatedClientSocket(LocalSocketManager manager, String request) {
            super(manager, 17, new PeerCred());
            requestBytes = request.getBytes(StandardCharsets.UTF_8);
        }

        @Override
        public Error read(byte[] bytes, MutableInt bytesRead) {
            int count = Math.min(bytes.length, requestBytes.length - requestOffset);
            if (count > 0) {
                System.arraycopy(requestBytes, requestOffset, bytes, 0, count);
                requestOffset += count;
            }
            bytesRead.value = count;
            return null;
        }

        @Override
        public Error send(byte[] bytes) {
            if (socketClosed) return new Error(208, "simulated closed duplex socket");
            sentBytes.write(bytes, 0, bytes.length);
            return null;
        }

        @Override
        public void close() throws IOException {
            socketClosed = true;
        }
    }
}
