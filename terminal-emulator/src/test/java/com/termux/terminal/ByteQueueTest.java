package com.termux.terminal;

import junit.framework.TestCase;

public class ByteQueueTest extends TestCase {

	private static void assertArrayEquals(byte[] expected, byte[] actual) {
		if (expected.length != actual.length) {
			fail("Difference array length");
		}
		for (int i = 0; i < expected.length; i++) {
			if (expected[i] != actual[i]) {
				fail("Inequals at index=" + i + ", expected=" + (int) expected[i] + ", actual=" + (int) actual[i]);
			}
		}
	}

	public void testCompleteWrites() throws Exception {
		ByteQueue q = new ByteQueue(10);
		assertTrue(q.write(new byte[]{1, 2, 3}, 0, 3));

		byte[] arr = new byte[10];
		assertEquals(3, q.read(arr, true));
		assertArrayEquals(new byte[]{1, 2, 3}, new byte[]{arr[0], arr[1], arr[2]});

		assertTrue(q.write(new byte[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10}, 0, 10));
		assertEquals(10, q.read(arr, true));
		assertArrayEquals(new byte[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10}, arr);
	}

	public void testQueueWraparound() throws Exception {
		ByteQueue q = new ByteQueue(10);

		byte[] origArray = new byte[]{1, 2, 3, 4, 5, 6};
		byte[] readArray = new byte[origArray.length];
		for (int i = 0; i < 20; i++) {
			q.write(origArray, 0, origArray.length);
			assertEquals(origArray.length, q.read(readArray, true));
			assertArrayEquals(origArray, readArray);
		}
	}

	public void testWriteNotesClosing() throws Exception {
		ByteQueue q = new ByteQueue(10);
		q.close();
		assertFalse(q.write(new byte[]{1, 2, 3}, 0, 3));
	}

	public void testReadNonBlocking() throws Exception {
		ByteQueue q = new ByteQueue(10);
		assertEquals(0, q.read(new byte[128], false));
	}

	public void testCloseWakesAllBlockedProducers() throws Exception {
		final ByteQueue q = new ByteQueue(4);
		assertTrue(q.write(new byte[]{1, 2, 3, 4}, 0, 4));

		final boolean[] results = new boolean[]{true, true};
		final java.util.concurrent.CountDownLatch started = new java.util.concurrent.CountDownLatch(2);
		Thread p1 = new Thread(() -> {
			started.countDown();
			results[0] = q.write(new byte[]{5}, 0, 1);
		});
		Thread p2 = new Thread(() -> {
			started.countDown();
			results[1] = q.write(new byte[]{6}, 0, 1);
		});
		p1.start();
		p2.start();
		assertTrue(started.await(2, java.util.concurrent.TimeUnit.SECONDS));
		Thread.sleep(50);

		q.close();
		p1.join(2000);
		p2.join(2000);
		assertFalse("Producer 1 stayed blocked after close()", p1.isAlive());
		assertFalse("Producer 2 stayed blocked after close()", p2.isAlive());
		assertFalse(results[0]);
		assertFalse(results[1]);
	}

}
