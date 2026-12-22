package com.alessiodp.parties.bukkit.addons.external.hooks;

import org.bukkit.OfflinePlayer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class PlaceholderCacheTest {
	private static final long FRESH = TimeUnit.SECONDS.toNanos(5);
	private static final String ID = "name";

	private final AtomicLong now = new AtomicLong(1_000_000L);
	private final UUID uuid = UUID.randomUUID();
	private OfflinePlayer player;
	private FakeCompute compute;
	private PlaceholderCache cache;
	private final List<LogRecord> warnings = new CopyOnWriteArrayList<>();
	private final Handler capture = new Handler() {
		@Override
		public void publish(LogRecord record) {
			if (record.getLevel() == Level.WARNING)
				warnings.add(record);
		}

		@Override
		public void flush() {}

		@Override
		public void close() {}
	};

	@BeforeEach
	public void setUp() {
		player = mock(OfflinePlayer.class);
		when(player.getUniqueId()).thenReturn(uuid);
		compute = new FakeCompute();
		cache = new PlaceholderCache(compute, FRESH, now::get);
		Logger logger = Logger.getLogger(PlaceholderCache.LOGGER_NAME);
		logger.setUseParentHandlers(false); // keep expected WARNs out of the build output
		logger.addHandler(capture);
	}

	@AfterEach
	public void tearDown() {
		compute.open();
		cache.shutdown();
		Logger logger = Logger.getLogger(PlaceholderCache.LOGGER_NAME);
		logger.removeHandler(capture);
		logger.setUseParentHandlers(true);
	}

	@Test
	public void testEmptyReturnsBlankAndSchedulesOneRefreshOffTheCaller() throws InterruptedException {
		compute.close();

		assertEquals("", cache.get(player, ID));
		assertTrue(compute.awaitEntered(), "a refresh was scheduled");
		assertEquals("", cache.get(player, ID)); // still in flight: not scheduled again
		compute.open();
		awaitIdle(ID);

		assertEquals(1, compute.calls.get());
		assertFalse(compute.threads.contains(Thread.currentThread()), "compute never runs on the caller");
		Thread worker = compute.threads.iterator().next();
		assertEquals(PlaceholderCache.THREAD_NAME, worker.getName());
		assertTrue(worker.isDaemon());
		assertEquals("v1", cache.get(player, ID));
	}

	@Test
	public void testFreshEntryIsReturnedWithoutRefresh() throws InterruptedException {
		populate();
		now.addAndGet(FRESH - 1);

		assertEquals("v1", cache.get(player, ID));
		assertFalse(cache.isRefreshing(uuid, ID));
		Thread.sleep(50);
		assertEquals(1, compute.calls.get());
	}

	@Test
	public void testStaleEntryReturnsOldValueAndSchedulesOneRefresh() throws InterruptedException {
		populate();
		compute.result = "v2";
		compute.close();
		now.addAndGet(FRESH);

		assertEquals("v1", cache.get(player, ID));
		assertTrue(compute.awaitEntered());
		assertEquals("v1", cache.get(player, ID));
		compute.open();
		awaitIdle(ID);

		assertEquals(2, compute.calls.get());
		assertEquals("v2", cache.get(player, ID));
	}

	@Test
	public void testTenConcurrentGetsOfAStaleKeyScheduleOneRefresh() throws InterruptedException {
		populate();
		compute.close();
		now.addAndGet(FRESH);

		CountDownLatch start = new CountDownLatch(1);
		List<String> results = new CopyOnWriteArrayList<>();
		List<Thread> callers = new ArrayList<>();
		for (int i = 0; i < 10; i++) {
			Thread caller = new Thread(() -> {
				try {
					start.await();
				} catch (InterruptedException ex) {
					return;
				}
				results.add(cache.get(player, ID));
			});
			caller.start();
			callers.add(caller);
		}
		start.countDown();
		for (Thread caller : callers)
			caller.join(5000);

		assertEquals(10, results.size());
		for (String result : results)
			assertEquals("v1", result);
		compute.open();
		awaitIdle(ID);
		assertEquals(2, compute.calls.get());
	}

	@Test
	public void testBlockingComputeNeverBlocksTheCaller() throws InterruptedException {
		populate();
		compute.close(); // never opened again in this test
		now.addAndGet(FRESH);

		assertEquals("v1", cache.get(player, ID)); // warms up, and parks the worker in compute
		assertTrue(compute.awaitEntered());

		assertTimeout(Duration.ofMillis(1), () -> assertEquals("v1", cache.get(player, ID)));
		assertTimeout(Duration.ofMillis(1), () -> assertEquals("", cache.get(player, "other")));
		assertTrue(cache.isRefreshing(uuid, ID));
	}

	@Test
	public void testFailingComputeKeepsOldValueAndRetries() throws InterruptedException {
		populate();
		compute.failure = new ConcurrentModificationException("torn read");
		now.addAndGet(FRESH);

		assertEquals("v1", cache.get(player, ID));
		awaitIdle(ID);
		assertEquals(2, compute.calls.get());

		assertEquals("v1", cache.get(player, ID)); // still stale: scheduled again
		awaitIdle(ID);
		assertEquals(3, compute.calls.get());
		assertEquals("v1", cache.get(player, ID));
		awaitIdle(ID);

		// Rate-limited: one WARN per minute, naming the identifier
		assertEquals(1, warnings.size());
		assertTrue(warnings.get(0).getMessage().contains("'" + ID + "'"));
		now.addAndGet(TimeUnit.MINUTES.toNanos(1));
		assertEquals("v1", cache.get(player, ID));
		awaitIdle(ID);
		assertEquals(2, warnings.size());
	}

	@Test
	public void testForgetDuringRefreshDropsTheResult() throws InterruptedException {
		compute.close();
		assertEquals("", cache.get(player, ID));
		assertTrue(compute.awaitEntered());

		cache.forget(uuid);
		compute.open();
		awaitIdle(ID);

		assertFalse(cache.isCached(uuid, ID));
		assertEquals("", cache.get(player, ID)); // and a new refresh starts
		awaitIdle(ID);
		assertEquals(2, compute.calls.get());
	}

	@Test
	public void testNullValueIsCachedAndReturnedAsNull() throws InterruptedException {
		compute.result = null;
		assertEquals("", cache.get(player, ID));
		awaitIdle(ID);

		assertTrue(cache.isCached(uuid, ID));
		assertNull(cache.get(player, ID));
	}

	@Test
	public void testShutdownClearsAndSchedulesNothing() throws InterruptedException {
		populate();
		cache.shutdown();

		assertFalse(cache.isCached(uuid, ID));
		assertEquals("", cache.get(player, ID));
		assertFalse(cache.isRefreshing(uuid, ID));
		Thread.sleep(50);
		assertEquals(1, compute.calls.get());
	}

	private void populate() throws InterruptedException {
		assertEquals("", cache.get(player, ID));
		awaitIdle(ID);
		assertEquals("v1", cache.get(player, ID));
		assertEquals(1, compute.calls.get());
		compute.entered.drainPermits();
	}

	private void awaitIdle(String identifier) throws InterruptedException {
		awaitTrue(() -> !cache.isRefreshing(uuid, identifier));
	}

	private static void awaitTrue(BooleanSupplier condition) throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		while (!condition.getAsBoolean()) {
			if (System.nanoTime() > deadline)
				throw new AssertionError("condition not reached within 5 s");
			Thread.sleep(1);
		}
	}

	/** A compute whose progress the test controls: it can be held at a gate, made to fail, and counted. */
	private static final class FakeCompute implements BiFunction<OfflinePlayer, String, String> {
		final AtomicInteger calls = new AtomicInteger();
		final Set<Thread> threads = ConcurrentHashMap.newKeySet();
		final Semaphore entered = new Semaphore(0);
		volatile String result = "v1";
		volatile RuntimeException failure;
		private volatile CountDownLatch gate = new CountDownLatch(0);

		@Override
		public String apply(OfflinePlayer player, String identifier) {
			calls.incrementAndGet();
			threads.add(Thread.currentThread());
			entered.release();
			try {
				gate.await();
			} catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
				throw new IllegalStateException("interrupted by shutdown", ex);
			}
			if (failure != null)
				throw failure;
			return result;
		}

		void close() {
			gate = new CountDownLatch(1);
		}

		void open() {
			gate.countDown();
		}

		boolean awaitEntered() throws InterruptedException {
			return entered.tryAcquire(5, TimeUnit.SECONDS);
		}
	}
}
