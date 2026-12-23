package com.avalok.ib.handler;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Assert;
import org.junit.Test;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.avalok.ib.IBContract;
import com.avalok.ib.controller.IBApiController;
import com.ib.client.Contract;
import com.ib.client.ContractDetails;

public class ContractDetailsToRedisQueryTest {

	@Test
	public void queryKeyNormalizesMultiplierAndStrikeFormats() {
		JSONObject j1 = optQuery("AAPL", "SMART", "USD", "20270115", "400", "Call", "100");
		JSONObject j2 = optQuery("AAPL", "SMART", "USD", "20270115", "400.0", "Call", "100.0");

		String k1 = ContractDetailsHandler.contractQueryKey(new IBContract(j1));
		String k2 = ContractDetailsHandler.contractQueryKey(new IBContract(j2));
		Assert.assertEquals(k1, k2);
	}

	@Test
	public void cachesNonEmptyResultSkipsOnFreshDetailsOnHitAndExpiresAfterTtl() throws Exception {
		AtomicLong now = new AtomicLong(10_000L);
		Map<Long, String> written = new LinkedHashMap<>();
		AtomicInteger ibCalls = new AtomicInteger();
		AtomicInteger freshCallbacks = new AtomicInteger();
		RedisQueryCoordinator coord = new RedisQueryCoordinator(written::put, now::get, 600_000L, 100);

		JSONObject q1 = optQuery("AAPL", "SMART", "USD", "20270115", "400", "Call", "100");
		JSONObject q2 = optQuery("AAPL", "SMART", "USD", "20270115", "400.0", "Call", "100.0");

		int apiId1 = ContractDetailsHandler.executeContractListQuery(q1, 100L, true, coord, (ibc, cb) -> {
			ibCalls.incrementAndGet();
			cb.onComplete(Collections.singletonList(sampleDetail(731112732, "AAPL", "SMART")), true);
			return 1001;
		}, list -> freshCallbacks.incrementAndGet());

		Assert.assertEquals(1001, apiId1);
		Assert.assertEquals(1, ibCalls.get());
		Assert.assertEquals(1, freshCallbacks.get());
		Assert.assertEquals(1, JSON.parseArray(written.get(100L)).size());

		// Same query with "100.0" hits cache: no IB call, no onFreshDetails, ibApiId = 0.
		int apiId2 = ContractDetailsHandler.executeContractListQuery(q2, 101L, true, coord, (ibc, cb) -> {
			ibCalls.incrementAndGet();
			return 1002;
		}, list -> freshCallbacks.incrementAndGet());

		Assert.assertEquals(0, apiId2);
		Assert.assertEquals(1, ibCalls.get());
		Assert.assertEquals(1, freshCallbacks.get());
		Assert.assertEquals(written.get(100L), written.get(101L));

		// After 10 minutes, cache expires and re-queries IB.
		now.addAndGet(600_000L);
		int apiId3 = ContractDetailsHandler.executeContractListQuery(q2, 102L, true, coord, (ibc, cb) -> {
			ibCalls.incrementAndGet();
			cb.onComplete(Collections.singletonList(sampleDetail(731112732, "AAPL", "SMART")), true);
			return 1003;
		}, list -> freshCallbacks.incrementAndGet());

		Assert.assertEquals(1003, apiId3);
		Assert.assertEquals(2, ibCalls.get());
		Assert.assertEquals(2, freshCallbacks.get());
	}

	@Test
	public void deduplicatesInFlightRequestsAndDoesNotCacheErrors() throws Exception {
		AtomicLong now = new AtomicLong(10_000L);
		Map<Long, String> written = new LinkedHashMap<>();
		AtomicInteger ibCalls = new AtomicInteger();
		AtomicReference<IBApiController.TrackedContractDetailsCallback> pending = new AtomicReference<>();
		RedisQueryCoordinator coord = new RedisQueryCoordinator(written::put, now::get, 600_000L, 100);

		JSONObject q = optQuery("700", "SEHK", "HKD", "20261230", "400", "Call", "100");
		int id1 = ContractDetailsHandler.executeContractListQuery(q, 200L, true, coord, (ibc, cb) -> {
			ibCalls.incrementAndGet();
			pending.set(cb);
			return 2001;
		}, null);
		int id2 = ContractDetailsHandler.executeContractListQuery(q, 201L, true, coord, (ibc, cb) -> {
			ibCalls.incrementAndGet();
			return 2002;
		}, null);

		Assert.assertEquals(2001, id1);
		Assert.assertEquals(2001, id2);
		Assert.assertEquals(1, ibCalls.get());

		// Simulate TWS error / disconnect: writes "[]" to both waiters and does not cache.
		pending.get().onComplete(Collections.emptyList(), false);
		Assert.assertEquals("[]", written.get(200L));
		Assert.assertEquals("[]", written.get(201L));

		int id3 = ContractDetailsHandler.executeContractListQuery(q, 202L, true, coord, (ibc, cb) -> {
			ibCalls.incrementAndGet();
			cb.onComplete(Collections.singletonList(sampleDetail(837140011, "700", "SEHK")), true);
			return 2003;
		}, null);
		Assert.assertEquals(2003, id3);
		Assert.assertEquals(2, ibCalls.get());
		Assert.assertEquals(1, JSON.parseArray(written.get(202L)).size());
	}

	@Test
	public void missingContractOrDisconnectedWritesEmptyAndThrows() {
		AtomicLong now = new AtomicLong(10_000L);
		Map<Long, String> written = new LinkedHashMap<>();
		RedisQueryCoordinator coord = new RedisQueryCoordinator(written::put, now::get, 600_000L, 100);

		try {
			ContractDetailsHandler.executeContractListQuery(null, 300L, true, coord, (ibc, cb) -> 3001, null);
			Assert.fail("Expected IllegalArgumentException");
		} catch (Exception expected) {
			Assert.assertTrue(expected instanceof IllegalArgumentException);
			Assert.assertEquals("[]", written.get(300L));
		}

		JSONObject q = optQuery("700", "SEHK", "HKD", "20261230", "400", "Call", "100");
		try {
			ContractDetailsHandler.executeContractListQuery(q, 301L, false, coord, (ibc, cb) -> 3002, null);
			Assert.fail("Expected IllegalStateException");
		} catch (Exception expected) {
			Assert.assertTrue(expected instanceof IllegalStateException);
			Assert.assertEquals("[]", written.get(301L));
		}
	}

	private static JSONObject optQuery(String symbol, String exchange, String currency,
			String expiry, String strike, String right, String multiplier) {
		JSONObject j = new JSONObject();
		j.put("symbol", symbol);
		j.put("secType", "OPT");
		j.put("exchange", exchange);
		j.put("currency", currency);
		j.put("lastTradeDateOrContractMonth", expiry);
		j.put("strike", strike);
		j.put("right", right);
		j.put("multiplier", multiplier);
		j.put("_fullDetailed", true);
		return j;
	}

	private static ContractDetails sampleDetail(int conid, String symbol, String exchange) {
		Contract c = new Contract();
		c.conid(conid);
		c.symbol(symbol);
		c.secType("OPT");
		c.exchange(exchange);
		c.currency("USD");
		c.lastTradeDateOrContractMonth("20270115");
		c.strike(400.0);
		c.right("C");
		c.multiplier("100.0");
		ContractDetails d = new ContractDetails();
		d.contract(c);
		return d;
	}
}
