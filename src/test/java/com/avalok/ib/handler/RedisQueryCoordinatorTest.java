package com.avalok.ib.handler;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Assert;
import org.junit.Test;

public class RedisQueryCoordinatorTest {

	@Test
	public void cachesNonEmptyResultWithinTtlAndExpiresAfterTtl() throws Exception {
		AtomicLong now = new AtomicLong(1_000L);
		Map<Long, String> written = new LinkedHashMap<>();
		AtomicInteger dispatches = new AtomicInteger();
		RedisQueryCoordinator coord = new RedisQueryCoordinator(written::put, now::get, 600_000L, 100);

		int id1 = coord.submit("AAPL", 10L, completion -> {
			dispatches.incrementAndGet();
			completion.complete("[{\"conid\":1}]", true);
			return 501;
		});
		Assert.assertEquals(501, id1);
		Assert.assertEquals("[{\"conid\":1}]", written.get(10L));
		Assert.assertEquals(1, dispatches.get());

		now.addAndGet(599_999L);
		int id2 = coord.submit("AAPL", 11L, completion -> {
			dispatches.incrementAndGet();
			return 502;
		});
		Assert.assertEquals(0, id2);
		Assert.assertEquals("[{\"conid\":1}]", written.get(11L));
		Assert.assertEquals(1, dispatches.get());

		now.addAndGet(1L);
		int id3 = coord.submit("AAPL", 12L, completion -> {
			dispatches.incrementAndGet();
			completion.complete("[{\"conid\":2}]", true);
			return 503;
		});
		Assert.assertEquals(503, id3);
		Assert.assertEquals("[{\"conid\":2}]", written.get(12L));
		Assert.assertEquals(2, dispatches.get());
	}

	@Test
	public void deduplicatesConcurrentInFlightQueries() throws Exception {
		AtomicLong now = new AtomicLong(1_000L);
		Map<Long, String> written = new LinkedHashMap<>();
		AtomicInteger dispatches = new AtomicInteger();
		AtomicReference<RedisQueryCoordinator.Completion> pending = new AtomicReference<>();
		RedisQueryCoordinator coord = new RedisQueryCoordinator(written::put, now::get, 600_000L, 100);

		int apiId1 = coord.submit("700", 20L, completion -> {
			dispatches.incrementAndGet();
			pending.set(completion);
			return 601;
		});
		int apiId2 = coord.submit("700", 21L, completion -> {
			dispatches.incrementAndGet();
			return 602;
		});

		Assert.assertEquals(601, apiId1);
		Assert.assertEquals(601, apiId2);
		Assert.assertEquals(1, dispatches.get());
		Assert.assertTrue(written.isEmpty());

		pending.get().complete("[{\"conid\":700}]", true);
		Assert.assertEquals("[{\"conid\":700}]", written.get(20L));
		Assert.assertEquals("[{\"conid\":700}]", written.get(21L));
	}

	@Test
	public void doesNotCacheEmptyOrUncacheableResult() throws Exception {
		AtomicLong now = new AtomicLong(1_000L);
		Map<Long, String> written = new LinkedHashMap<>();
		AtomicInteger dispatches = new AtomicInteger();
		RedisQueryCoordinator coord = new RedisQueryCoordinator(written::put, now::get, 600_000L, 100);

		coord.submit("EMPTY", 30L, completion -> {
			dispatches.incrementAndGet();
			completion.complete("[]", true);
			return 701;
		});
		coord.submit("EMPTY", 31L, completion -> {
			dispatches.incrementAndGet();
			completion.complete("[{\"conid\":9}]", false);
			return 702;
		});
		coord.submit("EMPTY", 32L, completion -> {
			dispatches.incrementAndGet();
			completion.complete("[{\"conid\":10}]", true);
			return 703;
		});

		Assert.assertEquals(3, dispatches.get());
		Assert.assertEquals("[]", written.get(30L));
		Assert.assertEquals("[{\"conid\":9}]", written.get(31L));
		Assert.assertEquals("[{\"conid\":10}]", written.get(32L));
	}

	@Test
	public void writerFailureForOneWaiterDoesNotBlockOthers() throws Exception {
		AtomicLong now = new AtomicLong(1_000L);
		Map<Long, String> written = new LinkedHashMap<>();
		AtomicReference<RedisQueryCoordinator.Completion> pending = new AtomicReference<>();
		RedisQueryCoordinator coord = new RedisQueryCoordinator((reqId, payload) -> {
			if (reqId == 40L) {
				throw new RuntimeException("simulated redis write error");
			}
			written.put(reqId, payload);
		}, now::get, 600_000L, 100);

		coord.submit("SPX", 40L, completion -> {
			pending.set(completion);
			return 801;
		});
		coord.submit("SPX", 41L, completion -> 802);

		pending.get().complete("[{\"tradingClass\":\"SPXW\"}]", true);
		Assert.assertFalse(written.containsKey(40L));
		Assert.assertEquals("[{\"tradingClass\":\"SPXW\"}]", written.get(41L));
	}

	@Test
	public void dispatchExceptionWritesEmptyAndDoesNotCache() throws Exception {
		AtomicLong now = new AtomicLong(1_000L);
		Map<Long, String> written = new LinkedHashMap<>();
		RedisQueryCoordinator coord = new RedisQueryCoordinator(written::put, now::get, 600_000L, 100);

		try {
			coord.submit("FAIL", 50L, completion -> {
				throw new IllegalStateException("not connected");
			});
			Assert.fail("Expected exception");
		} catch (IllegalStateException expected) {
			Assert.assertEquals("not connected", expected.getMessage());
		}
		Assert.assertEquals("[]", written.get(50L));

		int apiId = coord.submit("FAIL", 51L, completion -> {
			completion.complete("[{\"ok\":true}]", true);
			return 901;
		});
		Assert.assertEquals(901, apiId);
		Assert.assertEquals("[{\"ok\":true}]", written.get(51L));
	}

	@Test
	public void evictsOldestWhenCapacityReachedAndClearCacheWorks() throws Exception {
		AtomicLong now = new AtomicLong(1_000L);
		Map<Long, String> written = new LinkedHashMap<>();
		AtomicInteger dispatches = new AtomicInteger();
		RedisQueryCoordinator coord = new RedisQueryCoordinator(written::put, now::get, 600_000L, 2);

		coord.submit("K1", 1L, c -> { dispatches.incrementAndGet(); c.complete("[1]", true); return 1; });
		coord.submit("K2", 2L, c -> { dispatches.incrementAndGet(); c.complete("[2]", true); return 2; });
		coord.submit("K3", 3L, c -> { dispatches.incrementAndGet(); c.complete("[3]", true); return 3; });
		Assert.assertEquals(3, dispatches.get());

		// K1 was evicted; K2 and K3 remain cached.
		Assert.assertEquals(0, coord.submit("K2", 4L, c -> { dispatches.incrementAndGet(); return 4; }));
		Assert.assertEquals(0, coord.submit("K3", 5L, c -> { dispatches.incrementAndGet(); return 5; }));
		Assert.assertEquals(3, dispatches.get());

		coord.submit("K1", 6L, c -> { dispatches.incrementAndGet(); c.complete("[1b]", true); return 6; });
		Assert.assertEquals(4, dispatches.get());

		coord.clearCache();
		coord.submit("K3", 7L, c -> { dispatches.incrementAndGet(); c.complete("[3b]", true); return 7; });
		Assert.assertEquals(5, dispatches.get());
	}

	@Test
	public void failAllInFlightCompletesAllPendingWithEmpty() throws Exception {
		AtomicLong now = new AtomicLong(1_000L);
		Map<Long, String> written = new LinkedHashMap<>();
		RedisQueryCoordinator coord = new RedisQueryCoordinator(written::put, now::get, 600_000L, 100);

		coord.submit("A", 100L, c -> 1001);
		coord.submit("A", 101L, c -> 1002);
		coord.submit("B", 102L, c -> 1003);

		coord.failAllInFlight();
		Assert.assertEquals("[]", written.get(100L));
		Assert.assertEquals("[]", written.get(101L));
		Assert.assertEquals("[]", written.get(102L));
	}
}
