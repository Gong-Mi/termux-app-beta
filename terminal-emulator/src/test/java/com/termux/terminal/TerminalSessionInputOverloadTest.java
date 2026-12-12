package com.termux.terminal;

import junit.framework.TestCase;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Input admission overload must reject only that call, not fail the session. */
public class TerminalSessionInputOverloadTest extends TestCase {

    private static final class RecordingClient {
        final List<String> warnings = Collections.synchronizedList(new ArrayList<>());
        final AtomicReference<Throwable> escaped = new AtomicReference<>();

        final TerminalSessionClient proxy = (TerminalSessionClient) java.lang.reflect.Proxy.newProxyInstance(
            TerminalSessionClient.class.getClassLoader(), new Class<?>[] { TerminalSessionClient.class },
            (p, method, args) -> {
                if ("logWarn".equals(method.getName())) warnings.add(String.valueOf(args[1]));
                return null;
            });
    }

    private static final class Fixture implements AutoCloseable {
        final RecordingClient client = new RecordingClient();
        final TerminalSession session = new TerminalSession(
            "/unused", "/", new String[0], new String[0], null, client.proxy);
        final TerminalEmulator emulator = new TerminalEmulator(session, 80, 24, 8, 16, 100, client.proxy);
        final TerminalParserWorker worker = new TerminalParserWorker(
            emulator, session.mProcessToTerminalIOQueue, frame -> { }, client.proxy, session, 4096, 32768);
        private boolean started;

        Fixture() throws Exception {
            session.mEmulator = emulator;
            setField(session, "mParserWorker", worker);

            // Synthetic state only to exercise the public running-session input path.
            // This fixture owns no child; ownershipLost makes every signal path fail closed.
            session.mShellPid = 32123;
            setField(session, "mProcessOwnershipLost", true);
            assertTrue((Boolean) getField(session, "mProcessOwnershipLost"));

            Field threadField = TerminalParserWorker.class.getDeclaredField("mThread");
            threadField.setAccessible(true);
            ((Thread) threadField.get(worker)).setUncaughtExceptionHandler(
                (thread, error) -> client.escaped.set(error));
        }

        void startWorker() {
            worker.start();
            started = true;
        }

        @Override
        public void close() throws Exception {
            if (started) {
                worker.stop();
                assertTrue("parser worker leaked", worker.awaitStopped(5000));
            } else {
                worker.abort();
            }
            session.mProcessToTerminalIOQueue.close();
            session.mTerminalToProcessIOQueue.close();
        }
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static Object getField(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static String repeat(char value, int count) {
        char[] chars = new char[count];
        java.util.Arrays.fill(chars, value);
        return new String(chars);
    }

    private static void awaitInputDrained(TerminalParserWorker worker) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (worker.getPendingInputCommandCount() != 0 && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }
        assertEquals("all accepted input commands must execute and release their budget",
            0, worker.getPendingInputCommandCount());
        assertEquals(0, worker.getPendingInputBytes());
    }

    private static String readOutbound(TerminalSession session, int expectedBytes) {
        byte[] bytes = new byte[expectedBytes + 1];
        int count = session.mTerminalToProcessIOQueue.read(bytes, 0, bytes.length, false);
        assertEquals("outbound bytes differ from accepted input", expectedBytes, count);
        return new String(bytes, 0, count, StandardCharsets.UTF_8);
    }

    public void testByteBudgetRejectsOnlyNewInputAndLaterWritesRecover() throws Exception {
        try (Fixture f = new Fixture()) {
            int pasteChars = (TerminalParserWorker.MAX_PENDING_INPUT_BYTES - 16) / 3;
            String paste = repeat('p', pasteChars);
            f.session.paste(paste);
            assertEquals(TerminalParserWorker.MAX_PENDING_INPUT_BYTES - 1,
                f.worker.getPendingInputBytes());

            f.session.write(utf8("K"), 0, 1);
            assertEquals(TerminalParserWorker.MAX_PENDING_INPUT_BYTES, f.worker.getPendingInputBytes());
            assertEquals(2, f.worker.getPendingInputCommandCount());

            // A key rejected at a full byte budget is explicit and must not abort
            // or clear the previously accepted large paste and key.
            f.session.write(utf8("R"), 0, 1);
            assertNull("input overload must not become a terminal transport failure", f.session.getFailureCause());
            assertTrue("the running session must survive a rejected key", f.session.isRunning());
            assertEquals(TerminalParserWorker.MAX_PENDING_INPUT_BYTES, f.worker.getPendingInputBytes());
            assertEquals(2, f.worker.getPendingInputCommandCount());
            assertEquals("the refusal must be reported through the existing client logger",
                1, f.client.warnings.size());
            assertTrue(f.client.warnings.get(0).contains("OVERLOADED"));
            assertTrue(f.client.warnings.get(0).toLowerCase().contains("write"));

            f.startWorker();
            awaitInputDrained(f.worker);
            assertEquals("accepted large paste and following key must both reach the transport",
                paste + "K", readOutbound(f.session, paste.length() + 1));

            f.session.write(utf8("Z"), 0, 1);
            awaitInputDrained(f.worker);
            assertEquals("the same session must accept input after capacity returns",
                "Z", readOutbound(f.session, 1));
            assertNull(f.session.getFailureCause());
            assertTrue(f.client.escaped.get() == null);
        }
    }

    public void testFullCommandQueueRejectsKeyPasteAndMouseWithoutLosingAcceptedFifo() throws Exception {
        try (Fixture f = new Fixture()) {
            byte[] mouseModes = utf8("\033[?1000h\033[?1006h");
            f.emulator.append(mouseModes, mouseModes.length);

            byte[] acceptedKey = utf8("k");
            for (int i = 0; i < TerminalParserWorker.MAX_PENDING_INPUT_COMMANDS; i++) {
                f.session.write(acceptedKey, 0, acceptedKey.length);
            }
            assertEquals(TerminalParserWorker.MAX_PENDING_INPUT_COMMANDS,
                f.worker.getPendingInputCommandCount());

            f.session.write(utf8("R"), 0, 1);
            f.session.paste("rejected paste");
            f.session.sendMouseEvent(TerminalEmulator.MOUSE_LEFT_BUTTON, 1, 1, true);

            assertNull("full input queue must not fail the terminal session", f.session.getFailureCause());
            assertTrue("full input queue must not kill the user's session", f.session.isRunning());
            assertEquals("refused calls must not clear or charge/drop any accepted input",
                TerminalParserWorker.MAX_PENDING_INPUT_COMMANDS,
                f.worker.getPendingInputCommandCount());
            assertEquals(TerminalParserWorker.MAX_PENDING_INPUT_COMMANDS,
                f.worker.getPendingInputBytes());
            assertEquals(3, f.client.warnings.size());
            for (String warning : f.client.warnings) {
                assertTrue("overload feedback must name the refusal", warning.contains("OVERLOADED"));
            }

            f.startWorker();
            awaitInputDrained(f.worker);
            String initialOutput = readOutbound(f.session, TerminalParserWorker.MAX_PENDING_INPUT_COMMANDS);
            assertEquals("accepted input queued before overload must be retained",
                repeat('k', TerminalParserWorker.MAX_PENDING_INPUT_COMMANDS), initialOutput);
            f.session.write(utf8("z"), 0, 1);
            f.session.paste("P");
            f.session.sendMouseEvent(TerminalEmulator.MOUSE_LEFT_BUTTON, 1, 1, true);
            awaitInputDrained(f.worker);

            String expected = repeat('k', TerminalParserWorker.MAX_PENDING_INPUT_COMMANDS)
                + "zP\033[<0;1;1M";
            assertTrue("accepted command FIFO must survive refusal, drain, and later writes",
                expected.equals(initialOutput + readOutbound(f.session, expected.length() - initialOutput.length())));
            assertEquals("only the three rejected calls should produce feedback", 3, f.client.warnings.size());
            assertNull(f.session.getFailureCause());
            assertTrue(f.client.escaped.get() == null);
        }
    }

    public void testOversizedPasteIsRejectedWholeWithoutFailingTheSession() throws Exception {
        try (Fixture f = new Fixture()) {
            int tooManyChars = TerminalParserWorker.MAX_PENDING_INPUT_BYTES / 3 + 1;
            f.session.paste(repeat('x', tooManyChars));

            assertNull("an oversized paste rejection is not a transport failure", f.session.getFailureCause());
            assertTrue("an oversized paste must not terminate the running session", f.session.isRunning());
            assertEquals("oversized paste must be rejected whole", 0, f.worker.getPendingInputBytes());
            assertEquals(0, f.worker.getPendingInputCommandCount());
            assertEquals(1, f.client.warnings.size());
            assertTrue(f.client.warnings.get(0).contains("OVERLOADED"));
            assertTrue(f.client.warnings.get(0).toLowerCase().contains("paste"));
        }
    }

    public void testCjkPasteFitsParserButNotTransportDoesNotEndSession() throws Exception {
        try (Fixture f = new Fixture()) {
            String paste = repeat('中', 350000);
            assertTrue(utf8(paste).length > TerminalOutboundQueue.DEFAULT_MAX_PAYLOAD_BYTES);
            assertTrue((long) paste.length() * 3 + 16 < TerminalParserWorker.MAX_PENDING_INPUT_BYTES);
            f.session.write(utf8("A"), 0, 1);
            f.session.paste(paste);
            f.session.write(utf8("B"), 0, 1);
            f.startWorker();
            awaitInputDrained(f.worker);
            assertNull("writer overflow on a user paste killed the session", f.session.getFailureCause());
            assertEquals("AB", readOutbound(f.session, 2));
            assertTrue(f.session.isRunning());
            assertEquals(1, f.client.warnings.size());
            assertTrue(f.client.warnings.get(0).contains("paste"));
        }
    }

    public void testPendingWritesAndOccupiedWriterUseOneOutputBudget() throws Exception {
        try (Fixture f = new Fixture()) {
            int limit = TerminalOutboundQueue.DEFAULT_MAX_PAYLOAD_BYTES;
            byte[] occupied = new byte[limit - 2];
            assertEquals(TerminalOutboundQueue.OfferResult.ACCEPTED,
                f.session.mTerminalToProcessIOQueue.offer(occupied, 0, occupied.length));
            f.session.write(utf8("XY"), 0, 2);
            f.session.write(utf8("R"), 0, 1);
            f.session.paste("Q");
            f.session.sendMouseEvent(TerminalEmulator.MOUSE_LEFT_BUTTON, 1, 1, true);
            assertEquals("reject before claiming acceptance", 3, f.client.warnings.size());
            assertEquals(1, f.worker.getPendingInputCommandCount());
            f.startWorker();
            awaitInputDrained(f.worker);
            assertEquals(occupied.length, f.session.mTerminalToProcessIOQueue.read(occupied, false));
            assertEquals("XY", readOutbound(f.session, 2));
            f.session.write(utf8("Z"), 0, 1);
            awaitInputDrained(f.worker);
            assertEquals("Z", readOutbound(f.session, 1));
            assertNull(f.session.getFailureCause());
        }
    }

    public void testReservationsReturnedOnNoOpAbortAndWriterChunkPressure() throws Exception {
        try (Fixture f = new Fixture()) {
            f.session.sendMouseEvent(TerminalEmulator.MOUSE_LEFT_BUTTON_MOVED, 1, 1, true);
            f.session.paste("\033");
            f.startWorker();
            awaitInputDrained(f.worker);
            for (int i = 0; i < TerminalOutboundQueue.DEFAULT_MAX_CHUNKS; i++) {
                assertTrue(f.session.mTerminalToProcessIOQueue.write(new byte[] {1}, 0, 1));
            }
            f.session.write(utf8("Y"), 0, 1);
            assertEquals(1, f.client.warnings.size());
            assertNull(f.session.getFailureCause());
            assertEquals(TerminalOutboundQueue.DEFAULT_MAX_CHUNKS, f.session.mTerminalToProcessIOQueue.chunkCount());
        }
        try (Fixture f = new Fixture()) {
            f.session.paste("held");
            f.worker.abort();
            byte[] all = new byte[TerminalOutboundQueue.DEFAULT_MAX_PAYLOAD_BYTES];
            assertTrue(f.session.mTerminalToProcessIOQueue.write(all, 0, all.length));
        }
    }

    public void testProtocolReplyTransportRefusalStillFailsTheSession() throws Exception {
        try (Fixture f = new Fixture()) {
            byte[] fullOutput = new byte[TerminalOutboundQueue.DEFAULT_MAX_PAYLOAD_BYTES];
            assertEquals(TerminalOutboundQueue.OfferResult.ACCEPTED,
                f.session.mTerminalToProcessIOQueue.offer(fullOutput, 0, fullOutput.length));

            byte[] cursorPositionQuery = new byte[] { 27, '[', '6', 'n' };
            assertTrue(f.session.mProcessToTerminalIOQueue.write(
                cursorPositionQuery, 0, cursorPositionQuery.length));
            f.worker.requestAppend();
            f.startWorker();

            assertTrue("parser must stop after a protocol reply cannot be transported",
                f.worker.awaitStopped(5000));
            assertNotNull("accepted parser reply must not be silently discarded on transport refusal",
                f.session.getFailureCause());
            assertFalse("failed transport queue must be closed", f.session.mTerminalToProcessIOQueue.isOpen());
            assertEquals(0, f.session.mTerminalToProcessIOQueue.availableBytes());
            assertNull("ordinary transport failure must stay contained", f.client.escaped.get());
        }
    }
}
