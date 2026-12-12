package com.termux.terminal;

import org.junit.Test;

import java.io.FileDescriptor;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/** Host-JVM tests of PTY startup ownership; the fake backend never calls OS/JNI operations. */
public class PtyStartupTransactionTest {

    private static final int FAKE_PID = 48127;
    private static final int FAKE_MASTER_FD = 73;

    @Test(timeout = 5000)
    public void parserStartFailureDoesNotCreateChildOrPretendStartupSucceeded() throws Exception {
        Fixture f = new Fixture("parser-start");

        RuntimeException error = assertThrows(RuntimeException.class, f::start);

        assertEquals("parser-start", error.getMessage());
        assertEquals(0, f.createCalls.get());
        assertEquals(1, f.startupFailureCalls.get());
        assertEquals(1, f.failedFinishCalls.get());
        assertEquals(0, f.normalFinishCalls.get());
        assertEquals(0, f.killCalls.get());
        assertEquals(0, f.closeMasterCalls.get());
        assertNoStartedIoWorkers(f);
        f.joinStartedThreads();
    }

    @Test(timeout = 5000)
    public void waiterThreadStartFailurePrecedesChildCreation() throws Exception {
        Fixture f = new Fixture("waiter-start");

        RuntimeException error = assertThrows(RuntimeException.class, f::start);

        assertEquals("waiter-start", error.getMessage());
        assertEquals(0, f.createCalls.get());
        assertEquals(1, f.startupFailureCalls.get());
        assertEquals(1, f.failedFinishCalls.get());
        assertEquals(0, f.killCalls.get());
        assertNoStartedIoWorkers(f);
        f.joinStartedThreads();
    }

    @Test(timeout = 5000)
    public void createFailureBeforeChildHasNoDescriptorOrReap() throws Exception {
        Fixture f = new Fixture("create-before");

        RuntimeException error = assertThrows(RuntimeException.class, f::start);

        assertEquals("create-before", error.getMessage());
        assertEquals(1, f.createCalls.get());
        assertEquals(1, f.startupFailureCalls.get());
        assertEquals(1, f.failedFinishCalls.get());
        assertEquals(0, f.killCalls.get());
        assertEquals(0, f.waitForExitCalls.get());
        assertEquals(0, f.waitForCalls.get());
        assertEquals(0, f.closeMasterCalls.get());
        assertNoStartedIoWorkers(f);
        f.joinStartedThreads();
    }

    @Test(timeout = 5000)
    public void createFailureAfterPidPublicationStillKillsAndReapsOffCaller() throws Exception {
        Fixture f = new Fixture("create-after");

        RuntimeException error = assertThrows(RuntimeException.class, f::start);

        assertEquals("create-after", error.getMessage());
        assertEquals(1, f.startupFailureCalls.get());
        assertEquals(1, f.killCalls.get());
        // No master descriptor was returned to Java by the simulated throwing spawn.
        assertEquals(0, f.closeMasterCalls.get());
        assertEquals(0, f.normalFinishCalls.get());
        assertTrue("waiter must be running independently", f.waitEntered.await(1, TimeUnit.SECONDS));
        assertEquals("startup returned without waiting for child exit", 0, f.waitForCalls.get());

        f.allowWaitReturn.countDown();
        assertTrue("child was not reaped", f.reaped.await(1, TimeUnit.SECONDS));
        assertEquals(1, f.waitForExitCalls.get());
        assertEquals(1, f.waitForCalls.get());
        assertEquals(1, f.failedFinishCalls.get());
        f.joinStartedThreads();
    }

    @Test(timeout = 5000)
    public void secondDupFailureClosesFirstDupAndReapsChildExactlyOnce() throws Exception {
        Fixture f = new Fixture("dup-second");

        RuntimeException error = assertThrows(RuntimeException.class, f::start);

        assertEquals("dup-second", error.getMessage());
        assertEquals(1, f.startupFailureCalls.get());
        assertEquals(1, f.recordedChildCalls.get());
        assertEquals(1, f.killCalls.get());
        assertEquals(1, f.closeMasterCalls.get());
        assertEquals(1, f.closedDescriptors.size());
        assertSame(f.firstDuplicate, f.closedDescriptors.get(0));
        assertFalse(f.streamsRegistered);
        assertNoStartedIoWorkers(f);
        assertTrue(f.waitEntered.await(1, TimeUnit.SECONDS));
        assertEquals(0, f.waitForCalls.get());

        f.allowWaitReturn.countDown();
        assertTrue(f.reaped.await(1, TimeUnit.SECONDS));
        assertEquals(1, f.waitForExitCalls.get());
        assertEquals(1, f.waitForCalls.get());
        assertEquals(1, f.failedFinishCalls.get());
        assertEquals(0, f.normalFinishCalls.get());
        f.joinStartedThreads();
    }

    @Test(timeout = 5000)
    public void fcntlFailureClosesBothUnregisteredDuplicates() throws Exception {
        Fixture f = new Fixture("fcntl-second");

        RuntimeException error = assertThrows(RuntimeException.class, f::start);

        assertEquals("fcntl-second", error.getMessage());
        assertEquals(2, f.closedDescriptors.size());
        assertTrue(containsIdentity(f.closedDescriptors, f.firstDuplicate));
        assertTrue(containsIdentity(f.closedDescriptors, f.secondDuplicate));
        assertFalse(f.streamsRegistered);
        assertEquals(1, f.killCalls.get());
        assertEquals(1, f.closeMasterCalls.get());
        assertTrue(f.waitEntered.await(1, TimeUnit.SECONDS));
        f.allowWaitReturn.countDown();
        assertTrue(f.reaped.await(1, TimeUnit.SECONDS));
        assertEquals(1, f.waitForExitCalls.get());
        assertEquals(1, f.waitForCalls.get());
        assertEquals(1, f.failedFinishCalls.get());
        f.joinStartedThreads();
    }

    @Test(timeout = 5000)
    public void readerThreadStartFailureClosesRegisteredFdsBeforeAnyIoWorkerRuns() throws Exception {
        Fixture f = new Fixture("reader-start");

        RuntimeException error = assertThrows(RuntimeException.class, f::start);

        assertEquals("reader-start", error.getMessage());
        assertTrue(f.streamsRegistered);
        assertEquals(1, f.closeRegisteredCalls.get());
        assertEquals(2, f.closedDescriptors.size());
        assertTrue(containsIdentity(f.closedDescriptors, f.firstDuplicate));
        assertTrue(containsIdentity(f.closedDescriptors, f.secondDuplicate));
        assertFalse(f.startedThreadNames.contains("InputReader"));
        assertFalse(f.startedThreadNames.contains("OutputWriter"));
        assertEquals(1, f.killCalls.get());
        assertEquals(1, f.closeMasterCalls.get());
        assertTrue(f.waitEntered.await(1, TimeUnit.SECONDS));
        f.allowWaitReturn.countDown();
        assertTrue(f.reaped.await(1, TimeUnit.SECONDS));
        assertEquals(1, f.waitForExitCalls.get());
        assertEquals(1, f.waitForCalls.get());
        assertEquals(1, f.failedFinishCalls.get());
        assertTrue("unstarted reader unexpectedly ran", f.threadByName("InputReader").getState() == Thread.State.NEW);
        f.joinStartedThreads();
    }

    @Test(timeout = 5000)
    public void writerThreadStartFailureStopsStartedReaderAndClosesRegisteredFds() throws Exception {
        Fixture f = new Fixture("writer-start");

        RuntimeException error = assertThrows(RuntimeException.class, f::start);

        assertEquals("writer-start", error.getMessage());
        assertTrue(f.streamsRegistered);
        assertEquals(1, f.closeRegisteredCalls.get());
        assertEquals(2, f.closedDescriptors.size());
        assertTrue(containsIdentity(f.closedDescriptors, f.firstDuplicate));
        assertTrue(containsIdentity(f.closedDescriptors, f.secondDuplicate));
        assertTrue(f.readerStarted.await(1, TimeUnit.SECONDS));
        assertTrue("started reader did not stop after rollback", f.readerStopped.await(1, TimeUnit.SECONDS));
        assertEquals(1, f.killCalls.get());
        assertEquals(1, f.closeMasterCalls.get());
        assertTrue(f.waitEntered.await(1, TimeUnit.SECONDS));
        assertEquals(0, f.waitForCalls.get());

        f.allowWaitReturn.countDown();
        assertTrue(f.reaped.await(1, TimeUnit.SECONDS));
        assertEquals(1, f.waitForExitCalls.get());
        assertEquals(1, f.waitForCalls.get());
        assertEquals(1, f.failedFinishCalls.get());
        assertEquals(0, f.normalFinishCalls.get());
        assertTrue("unstarted writer unexpectedly ran", f.threadByName("OutputWriter").getState() == Thread.State.NEW);
        f.joinStartedThreads();
    }

    @Test(timeout = 5000)
    public void pidCallbackFailureIsPropagatedAndDoesNotBecomeNormalStartup() throws Exception {
        Fixture f = new Fixture("pid-callback");

        RuntimeException error = assertThrows(RuntimeException.class, f::start);

        assertEquals("pid-callback", error.getMessage());
        assertEquals(1, f.pidCallbackCalls.get());
        assertEquals(1, f.startupFailureCalls.get());
        assertEquals(1, f.killCalls.get());
        assertEquals(1, f.closeMasterCalls.get());
        assertEquals(0, f.normalFinishCalls.get());
        assertNoStartedIoWorkers(f);
        assertTrue(f.waitEntered.await(1, TimeUnit.SECONDS));
        f.allowWaitReturn.countDown();
        assertTrue(f.reaped.await(1, TimeUnit.SECONDS));
        assertEquals(1, f.waitForExitCalls.get());
        assertEquals(1, f.waitForCalls.get());
        assertEquals(1, f.failedFinishCalls.get());
        f.joinStartedThreads();
    }

    @Test(timeout = 5000)
    public void invalidMasterAfterChildCreationStillNotifiesThenFailsAndReaps() throws Exception {
        Fixture f = new Fixture("invalid-master");

        RuntimeException error = assertThrows(RuntimeException.class, f::start);

        assertTrue(error.getMessage().contains("invalid process or descriptor"));
        assertEquals(1, f.recordedChildCalls.get());
        assertEquals(1, f.pidCallbackCalls.get());
        assertEquals(0, f.duplicateCalls);
        assertEquals(1, f.killCalls.get());
        assertEquals(0, f.closeMasterCalls.get());
        assertNoStartedIoWorkers(f);
        assertTrue(f.waitEntered.await(1, TimeUnit.SECONDS));
        f.allowWaitReturn.countDown();
        assertTrue(f.reaped.await(1, TimeUnit.SECONDS));
        assertEquals(1, f.waitForExitCalls.get());
        assertEquals(1, f.waitForCalls.get());
        assertEquals(1, f.failedFinishCalls.get());
        assertEquals(0, f.normalFinishCalls.get());
        f.joinStartedThreads();
    }

    @Test(timeout = 5000)
    public void fileDescriptorWrappingFailureClosesMasterAndReapsChild() throws Exception {
        Fixture f = new Fixture("wrap");

        RuntimeException error = assertThrows(RuntimeException.class, f::start);

        assertEquals("wrap", error.getMessage());
        assertEquals(1, f.recordedChildCalls.get());
        assertEquals(1, f.pidCallbackCalls.get());
        assertEquals(1, f.closeMasterCalls.get());
        assertEquals(0, f.duplicateCalls);
        assertEquals(1, f.killCalls.get());
        assertNoStartedIoWorkers(f);
        assertTrue(f.waitEntered.await(1, TimeUnit.SECONDS));
        f.allowWaitReturn.countDown();
        assertTrue(f.reaped.await(1, TimeUnit.SECONDS));
        assertEquals(1, f.waitForExitCalls.get());
        assertEquals(1, f.waitForCalls.get());
        assertEquals(1, f.failedFinishCalls.get());
        f.joinStartedThreads();
    }

    @Test(timeout = 5000)
    public void successfulStartupStartsAllWorkersAndReportsOneNormalReap() throws Exception {
        Fixture f = new Fixture(null);

        f.start();

        assertEquals(1, f.createCalls.get());
        assertEquals(1, f.recordedChildCalls.get());
        assertEquals(1, f.pidCallbackCalls.get());
        assertEquals(0, f.startupFailureCalls.get());
        assertEquals(0, f.killCalls.get());
        assertEquals(0, f.closeMasterCalls.get());
        assertTrue(f.streamsRegistered);
        assertEquals(0, f.closedDescriptors.size());
        assertTrue(f.waitEntered.await(1, TimeUnit.SECONDS));
        assertTrue(f.startedThreadNames.contains("InputReader"));
        assertTrue(f.startedThreadNames.contains("OutputWriter"));
        assertEquals(0, f.normalFinishCalls.get());

        f.allowWaitReturn.countDown();
        assertTrue(f.reaped.await(1, TimeUnit.SECONDS));
        assertEquals(1, f.waitForExitCalls.get());
        assertEquals(1, f.waitForCalls.get());
        assertEquals(1, f.normalFinishCalls.get());
        assertEquals(0, f.failedFinishCalls.get());
        f.joinStartedThreads();
    }

    private static void assertNoStartedIoWorkers(Fixture f) {
        assertFalse(f.startedThreadNames.contains("InputReader"));
        assertFalse(f.startedThreadNames.contains("OutputWriter"));
    }

    private static boolean containsIdentity(List<FileDescriptor> values, FileDescriptor target) {
        for (FileDescriptor value : values) if (value == target) return true;
        return false;
    }

    private static final class Fixture {
        final String failAt;
        final AtomicInteger createCalls = new AtomicInteger();
        final AtomicInteger recordedChildCalls = new AtomicInteger();
        final AtomicInteger pidCallbackCalls = new AtomicInteger();
        final AtomicInteger startupFailureCalls = new AtomicInteger();
        final AtomicInteger killCalls = new AtomicInteger();
        final AtomicInteger closeMasterCalls = new AtomicInteger();
        final AtomicInteger closeRegisteredCalls = new AtomicInteger();
        final AtomicInteger waitForExitCalls = new AtomicInteger();
        final AtomicInteger waitForCalls = new AtomicInteger();
        final AtomicInteger normalFinishCalls = new AtomicInteger();
        final AtomicInteger failedFinishCalls = new AtomicInteger();
        final CountDownLatch waitEntered = new CountDownLatch(1);
        final CountDownLatch allowWaitReturn = new CountDownLatch(1);
        final CountDownLatch reaped = new CountDownLatch(1);
        final CountDownLatch readerStarted = new CountDownLatch(1);
        final CountDownLatch releaseReader = new CountDownLatch(1);
        final CountDownLatch readerStopped = new CountDownLatch(1);
        final FileDescriptor firstDuplicate = new FileDescriptor();
        final FileDescriptor secondDuplicate = new FileDescriptor();
        final List<FileDescriptor> closedDescriptors = Collections.synchronizedList(new ArrayList<>());
        final Set<FileDescriptor> closedIdentities = Collections.newSetFromMap(new IdentityHashMap<>());
        final List<String> startedThreadNames = Collections.synchronizedList(new ArrayList<>());
        final List<Thread> createdThreads = Collections.synchronizedList(new ArrayList<>());
        volatile boolean streamsRegistered;
        volatile boolean childRecorded;
        volatile int recordedMaster = -1;
        volatile Throwable startupError;
        volatile int duplicateCalls;
        volatile int configureCalls;
        volatile boolean startupFailed;

        Fixture(String failAt) {
            this.failAt = failAt;
        }

        void start() {
            PtyStartupTransaction.start(operations(), launcher());
        }

        PtyStartupTransaction.ThreadLauncher launcher() {
            return new PtyStartupTransaction.ThreadLauncher() {
                @Override
                Thread create(String name, Runnable task) {
                    Thread thread = super.create(name, task);
                    createdThreads.add(thread);
                    return thread;
                }

                @Override
                void start(Thread thread) {
                    String name = thread.getName();
                    if (failsToStart(name)) throw new IllegalStateException(failAt);
                    startedThreadNames.add(shortName(name));
                    super.start(thread);
                }
            };
        }

        private boolean failsToStart(String name) {
            return ("waiter-start".equals(failAt) && name.contains("Waiter"))
                || ("reader-start".equals(failAt) && name.contains("InputReader"))
                || ("writer-start".equals(failAt) && name.contains("OutputWriter"));
        }

        private String shortName(String name) {
            if (name.contains("Waiter")) return "Waiter";
            if (name.contains("InputReader")) return "InputReader";
            if (name.contains("OutputWriter")) return "OutputWriter";
            return name;
        }

        PtyStartupTransaction.Operations operations() {
            return new PtyStartupTransaction.Operations() {
                @Override
                public void startParser() {
                    if ("parser-start".equals(failAt)) throw new IllegalStateException(failAt);
                }

                @Override
                public int createSubprocess(int[] processId) {
                    createCalls.incrementAndGet();
                    if ("create-before".equals(failAt)) throw new IllegalStateException(failAt);
                    processId[0] = FAKE_PID;
                    if ("create-after".equals(failAt)) throw new IllegalStateException(failAt);
                    return "invalid-master".equals(failAt) ? -1 : FAKE_MASTER_FD;
                }

                @Override
                public void recordChild(int processId, int masterFd) {
                    assertEquals(FAKE_PID, processId);
                    recordedChildCalls.incrementAndGet();
                    childRecorded = true;
                    recordedMaster = masterFd;
                }

                @Override
                public void notifyChildStarted(int processId) {
                    assertEquals(FAKE_PID, processId);
                    pidCallbackCalls.incrementAndGet();
                    if ("pid-callback".equals(failAt)) throw new IllegalStateException(failAt);
                }

                @Override
                public FileDescriptor wrapMaster(int masterFd) {
                    assertEquals(FAKE_MASTER_FD, masterFd);
                    if ("wrap".equals(failAt)) throw new IllegalStateException(failAt);
                    return new FileDescriptor();
                }

                @Override
                public FileDescriptor duplicate(FileDescriptor fd) {
                    int call = ++duplicateCalls;
                    if (call == 1) return firstDuplicate;
                    if ("dup-second".equals(failAt)) throw new IllegalStateException(failAt);
                    return secondDuplicate;
                }

                @Override
                public void configureNonblocking(FileDescriptor fd) {
                    int call = ++configureCalls;
                    if ("fcntl-second".equals(failAt) && call == 2) throw new IllegalStateException(failAt);
                }

                @Override
                public void registerStreams(FileDescriptor input, FileDescriptor output) {
                    assertSame(firstDuplicate, input);
                    assertSame(secondDuplicate, output);
                    streamsRegistered = true;
                }

                @Override
                public Runnable inputReader(FileDescriptor input, int processId) {
                    return () -> {
                        readerStarted.countDown();
                        try {
                            if ("writer-start".equals(failAt)) releaseReader.await();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        } finally {
                            readerStopped.countDown();
                        }
                    };
                }

                @Override
                public Runnable outputWriter(FileDescriptor output, int processId) {
                    return () -> { };
                }

                @Override
                public void closeUnregistered(FileDescriptor fd) {
                    if (closedIdentities.add(fd)) closedDescriptors.add(fd);
                }

                @Override
                public void closeMaster(int masterFd) {
                    assertTrue(masterFd >= 0);
                    closeMasterCalls.incrementAndGet();
                }

                @Override
                public int waitForExit(int processId) {
                    assertEquals(FAKE_PID, processId);
                    waitForExitCalls.incrementAndGet();
                    waitEntered.countDown();
                    try {
                        allowWaitReturn.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                    return 137;
                }

                @Override
                public void processExitObserved(int processId, int status) {
                    assertEquals(FAKE_PID, processId);
                    assertEquals(137, status);
                }

                @Override
                public int waitFor(int processId) {
                    assertEquals(FAKE_PID, processId);
                    waitForCalls.incrementAndGet();
                    return 137;
                }

                @Override
                public void processReaped(int processId, int status) {
                    assertEquals(FAKE_PID, processId);
                    assertEquals(137, status);
                    if (startupFailed) failedFinishCalls.incrementAndGet();
                    else normalFinishCalls.incrementAndGet();
                    reaped.countDown();
                }

                @Override
                public void waitFailed(int processId, Throwable error) {
                    startupError = error;
                }

                @Override
                public void startupFailed(Throwable error, int processId) {
                    startupFailed = true;
                    startupError = error;
                    startupFailureCalls.incrementAndGet();
                    if (streamsRegistered && closeRegisteredCalls.getAndIncrement() == 0) {
                        if (closedIdentities.add(firstDuplicate)) closedDescriptors.add(firstDuplicate);
                        if (closedIdentities.add(secondDuplicate)) closedDescriptors.add(secondDuplicate);
                        releaseReader.countDown();
                    }
                    if (childRecorded && recordedMaster >= 0) {
                        closeMaster(recordedMaster);
                    }
                    if (processId > 0) killCalls.incrementAndGet();
                    else failedFinishCalls.incrementAndGet();
                }
            };
        }

        Thread threadByName(String fragment) {
            synchronized (createdThreads) {
                for (Thread thread : createdThreads) if (thread.getName().contains(fragment)) return thread;
            }
            fail("missing thread: " + fragment);
            return null;
        }

        void joinStartedThreads() throws InterruptedException {
            synchronized (createdThreads) {
                for (Thread thread : createdThreads) {
                    if (thread.getState() != Thread.State.NEW && thread.isAlive()) thread.join(1000);
                    if (thread.isAlive()) fail("thread did not exit: " + thread.getName());
                }
            }
        }
    }
}
