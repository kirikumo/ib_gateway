package com.avalok.ib.handler;

import static com.bitex.util.DebugUtil.*;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.LongSupplier;

/**
 * Coordinates short-TTL in-memory caching and single-flight deduplication for
 * Redis-backed IB query commands (FIND_CONTRACTS_TO_REDIS, FIND_SEC_DEF_OPT_PARAMS).
 */
public class RedisQueryCoordinator {
	public static final long DEFAULT_CACHE_TTL_MS = 10L * 60 * 1000;
	public static final int DEFAULT_MAX_CACHE_ENTRIES = 2000;
	public static final String EMPTY_ARRAY_JSON = "[]";

	public interface Completion {
		void complete(String jsonArray, boolean cacheable);
	}

	public interface QueryDispatcher {
		int dispatch(Completion completion) throws Exception;
	}

	private static final class CacheEntry {
		final String payload;
		final long expiresAtMs;

		CacheEntry(String payload, long expiresAtMs) {
			this.payload = payload;
			this.expiresAtMs = expiresAtMs;
		}
	}

	private static final class InFlightGroup {
		final String queryKey;
		final List<Long> reqIds = new ArrayList<>();
		volatile int ibApiId = 0;
		boolean completed = false;

		InFlightGroup(String queryKey, long firstReqId) {
			this.queryKey = queryKey;
			this.reqIds.add(firstReqId);
		}
	}

	private final Object lock = new Object();
	private final LinkedHashMap<String, CacheEntry> cache = new LinkedHashMap<>();
	private final Map<String, InFlightGroup> inFlight = new LinkedHashMap<>();
	private final BiConsumer<Long, String> resultWriter;
	private final LongSupplier clock;
	private final long cacheTtlMs;
	private final int maxCacheEntries;

	public RedisQueryCoordinator(BiConsumer<Long, String> resultWriter) {
		this(resultWriter, System::currentTimeMillis, DEFAULT_CACHE_TTL_MS, DEFAULT_MAX_CACHE_ENTRIES);
	}

	/** Test only: injects fake clock, TTL, and capacity. Production uses RedisQueryCoordinator(BiConsumer). */
	RedisQueryCoordinator(BiConsumer<Long, String> resultWriter, LongSupplier clock,
			long cacheTtlMs, int maxCacheEntries) {
		this.resultWriter = resultWriter;
		this.clock = clock;
		this.cacheTtlMs = cacheTtlMs;
		this.maxCacheEntries = maxCacheEntries;
	}

	public int submit(String queryKey, long reqId, QueryDispatcher dispatcher) throws Exception {
		String cachedPayload = null;
		InFlightGroup existingGroup = null;
		InFlightGroup newGroup = null;

		synchronized (lock) {
			long now = clock.getAsLong();
			CacheEntry entry = cache.get(queryKey);
			if (entry != null) {
				if (now < entry.expiresAtMs) {
					cachedPayload = entry.payload;
				} else {
					cache.remove(queryKey);
				}
			}

			if (cachedPayload == null) {
				existingGroup = inFlight.get(queryKey);
				if (existingGroup != null) {
					existingGroup.reqIds.add(reqId);
				} else {
					newGroup = new InFlightGroup(queryKey, reqId);
					inFlight.put(queryKey, newGroup);
				}
			}
		}

		if (cachedPayload != null) {
			safeWrite(reqId, cachedPayload);
			return 0;
		}
		if (existingGroup != null) {
			return existingGroup.ibApiId;
		}

		final InFlightGroup group = newGroup;
		try {
			int apiId = dispatcher.dispatch((jsonArray, cacheable) -> finish(group, jsonArray, cacheable));
			group.ibApiId = apiId;
			return apiId;
		} catch (Exception e) {
			finish(group, EMPTY_ARRAY_JSON, false);
			throw e;
		}
	}

	public void writeEmpty(long reqId) {
		safeWrite(reqId, EMPTY_ARRAY_JSON);
	}

	public void clearCache() {
		synchronized (lock) {
			cache.clear();
		}
	}

	public void failAllInFlight() {
		List<InFlightGroup> groups;
		synchronized (lock) {
			groups = new ArrayList<>(inFlight.values());
		}
		for (InFlightGroup group : groups) {
			finish(group, EMPTY_ARRAY_JSON, false);
		}
	}

	private void finish(InFlightGroup group, String jsonArray, boolean cacheable) {
		String payload = jsonArray == null ? EMPTY_ARRAY_JSON : jsonArray;
		List<Long> waiters;
		synchronized (lock) {
			if (group.completed) {
				return;
			}
			group.completed = true;
			inFlight.remove(group.queryKey, group);
			waiters = new ArrayList<>(group.reqIds);
			if (cacheable && isNonEmptyArray(payload)) {
				putCacheLocked(group.queryKey, payload, clock.getAsLong());
			}
		}
		for (Long reqId : waiters) {
			safeWrite(reqId, payload);
		}
	}

	private void putCacheLocked(String queryKey, String payload, long now) {
		cache.remove(queryKey);
		if (cache.size() >= maxCacheEntries) {
			Iterator<Map.Entry<String, CacheEntry>> it = cache.entrySet().iterator();
			while (it.hasNext()) {
				if (now >= it.next().getValue().expiresAtMs) {
					it.remove();
				}
			}
		}
		while (cache.size() >= maxCacheEntries && !cache.isEmpty()) {
			Iterator<String> it = cache.keySet().iterator();
			it.next();
			it.remove();
		}
		cache.put(queryKey, new CacheEntry(payload, now + cacheTtlMs));
	}

	private void safeWrite(long reqId, String payload) {
		try {
			resultWriter.accept(reqId, payload);
		} catch (Exception e) {
			err("Failed to write query result for reqId " + reqId + ": " + e.getMessage());
		}
	}

	static boolean isNonEmptyArray(String json) {
		if (json == null) return false;
		String trimmed = json.trim();
		return trimmed.startsWith("[") && trimmed.endsWith("]") && !EMPTY_ARRAY_JSON.equals(trimmed);
	}
}
