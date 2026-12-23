package com.avalok.ib.handler;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

import org.junit.Assert;
import org.junit.Test;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;

public class SecDefOptParamsHandlerTest {

	@Test
	public void parsesValidSpecsAndNormalizesQueryKey() {
		JSONObject j1 = new JSONObject();
		j1.put("underlyingSymbol", " AAPL ");
		j1.put("underlyingSecType", "stk");
		j1.put("underlyingConId", 265598);

		SecDefOptParamsHandler.QuerySpec spec1 = SecDefOptParamsHandler.parseAndValidate(j1);
		Assert.assertEquals("AAPL", spec1.underlyingSymbol);
		Assert.assertEquals("STK", spec1.underlyingSecType);
		Assert.assertEquals(265598, spec1.underlyingConId);
		Assert.assertEquals("", spec1.futFopExchange);
		Assert.assertEquals("STK|AAPL|265598|", spec1.queryKey());

		JSONObject j2 = new JSONObject();
		j2.put("underlyingSymbol", "ES");
		j2.put("underlyingSecType", "FUT");
		j2.put("underlyingConId", 495512552);
		j2.put("futFopExchange", " CME ");

		SecDefOptParamsHandler.QuerySpec spec2 = SecDefOptParamsHandler.parseAndValidate(j2);
		Assert.assertEquals("FUT|ES|495512552|CME", spec2.queryKey());

		JSONObject j3 = new JSONObject();
		j3.put("underlyingSymbol", "SPX");
		j3.put("underlyingSecType", "IND");
		j3.put("underlyingConId", 416904);
		j3.put("futFopExchange", "");
		Assert.assertEquals("IND|SPX|416904|", SecDefOptParamsHandler.parseAndValidate(j3).queryKey());
	}

	@Test
	public void rejectsMissingOrInvalidParams() {
		assertInvalid(null);

		JSONObject noSymbol = new JSONObject();
		noSymbol.put("underlyingSecType", "STK");
		noSymbol.put("underlyingConId", 265598);
		assertInvalid(noSymbol);

		JSONObject badSecType = new JSONObject();
		badSecType.put("underlyingSymbol", "AAPL");
		badSecType.put("underlyingSecType", "OPT");
		badSecType.put("underlyingConId", 265598);
		assertInvalid(badSecType);

		JSONObject fopSecType = new JSONObject();
		fopSecType.put("underlyingSymbol", "ES");
		fopSecType.put("underlyingSecType", "FOP");
		fopSecType.put("underlyingConId", 495512552);
		assertInvalid(fopSecType);

		JSONObject zeroConId = new JSONObject();
		zeroConId.put("underlyingSymbol", "AAPL");
		zeroConId.put("underlyingSecType", "STK");
		zeroConId.put("underlyingConId", 0);
		assertInvalid(zeroConId);

		JSONObject negativeConId = new JSONObject();
		negativeConId.put("underlyingSymbol", "AAPL");
		negativeConId.put("underlyingSecType", "STK");
		negativeConId.put("underlyingConId", -5);
		assertInvalid(negativeConId);
	}

	@Test
	public void sortsExpirationsAndStrikesNormalizesMultiplierAndKeepsAllTradingClasses() {
		SecDefOptParamsHandler.Collector collector = new SecDefOptParamsHandler.Collector();
		collector.add("CBOE", 416904, "SPX", "100.0",
				new HashSet<>(Arrays.asList("20270319", "20261218", "20270115")),
				new HashSet<>(Arrays.asList(5100.0, 4950.5, 5000.0)));
		collector.add("CBOE", 416904, "SPXW", "100.0",
				new HashSet<>(Arrays.asList("20261224", "20261223")),
				new HashSet<>(Arrays.asList(5025.0, 5000.0)));

		Assert.assertFalse(collector.isEmpty());
		JSONArray arr = JSON.parseArray(collector.toJsonString());
		Assert.assertEquals(2, arr.size());

		JSONObject first = arr.getJSONObject(0);
		Assert.assertEquals("CBOE", first.getString("exchange"));
		Assert.assertEquals(416904, first.getIntValue("underlyingConId"));
		Assert.assertEquals("SPX", first.getString("tradingClass"));
		Assert.assertEquals("100", first.getString("multiplier"));
		Assert.assertEquals(Arrays.asList("20261218", "20270115", "20270319"),
				first.getJSONArray("expirations").toJavaList(String.class));
		List<Double> strikes = first.getJSONArray("strikes").toJavaList(Double.class);
		Assert.assertEquals(Arrays.asList(4950.5, 5000.0, 5100.0), strikes);

		JSONObject second = arr.getJSONObject(1);
		Assert.assertEquals("SPXW", second.getString("tradingClass"));
		Assert.assertEquals("100", second.getString("multiplier"));
		Assert.assertEquals(Arrays.asList("20261223", "20261224"),
				second.getJSONArray("expirations").toJavaList(String.class));
	}

	@Test
	public void emptyCollectorSerializesToEmptyArray() {
		SecDefOptParamsHandler.Collector collector = new SecDefOptParamsHandler.Collector();
		Assert.assertTrue(collector.isEmpty());
		Assert.assertEquals("[]", collector.toJsonString());
		collector.add("SEHK", 152791428, "TCH", "100.0", Collections.emptySet(), Collections.emptySet());
		JSONArray arr = JSON.parseArray(collector.toJsonString());
		Assert.assertEquals(1, arr.size());
		Assert.assertEquals("100", arr.getJSONObject(0).getString("multiplier"));
	}

	@Test
	public void executeQueryWritesEmptyOnInvalidOrDisconnectedAndCachesSuccess() throws Exception {
		java.util.Map<Long, String> written = new java.util.LinkedHashMap<>();
		java.util.concurrent.atomic.AtomicLong now = new java.util.concurrent.atomic.AtomicLong(1_000L);
		java.util.concurrent.atomic.AtomicInteger ibCalls = new java.util.concurrent.atomic.AtomicInteger();
		RedisQueryCoordinator coord = new RedisQueryCoordinator(written::put, now::get, 600_000L, 100);

		JSONObject invalid = new JSONObject();
		invalid.put("underlyingSymbol", "AAPL");
		invalid.put("underlyingSecType", "OPT");
		invalid.put("underlyingConId", 265598);
		try {
			SecDefOptParamsHandler.executeQuery(invalid, 1L, true, coord, (spec, cb) -> 99);
			Assert.fail("Expected IllegalArgumentException");
		} catch (IllegalArgumentException expected) {
			Assert.assertEquals("[]", written.get(1L));
		}

		JSONObject valid = new JSONObject();
		valid.put("underlyingSymbol", "AAPL");
		valid.put("underlyingSecType", "STK");
		valid.put("underlyingConId", 265598);
		try {
			SecDefOptParamsHandler.executeQuery(valid, 2L, false, coord, (spec, cb) -> 99);
			Assert.fail("Expected IllegalStateException");
		} catch (IllegalStateException expected) {
			Assert.assertEquals("[]", written.get(2L));
		}

		int apiId1 = SecDefOptParamsHandler.executeQuery(valid, 3L, true, coord, (spec, cb) -> {
			ibCalls.incrementAndGet();
			cb.onParam("SMART", 265598, "AAPL", "100.0",
					Collections.singleton("20270115"), Collections.singleton(400.0));
			cb.onEnd(true);
			return 501;
		});
		Assert.assertEquals(501, apiId1);
		Assert.assertEquals(1, ibCalls.get());
		Assert.assertEquals("100", JSON.parseArray(written.get(3L)).getJSONObject(0).getString("multiplier"));

		int apiId2 = SecDefOptParamsHandler.executeQuery(valid, 4L, true, coord, (spec, cb) -> {
			ibCalls.incrementAndGet();
			return 502;
		});
		Assert.assertEquals(0, apiId2);
		Assert.assertEquals(1, ibCalls.get());
		Assert.assertEquals(written.get(3L), written.get(4L));

		// Error completion writes "[]" and is not cached.
		JSONObject spx = new JSONObject();
		spx.put("underlyingSymbol", "SPX");
		spx.put("underlyingSecType", "IND");
		spx.put("underlyingConId", 416904);
		SecDefOptParamsHandler.executeQuery(spx, 5L, true, coord, (spec, cb) -> {
			ibCalls.incrementAndGet();
			cb.onEnd(false);
			return 503;
		});
		Assert.assertEquals("[]", written.get(5L));

		SecDefOptParamsHandler.executeQuery(spx, 6L, true, coord, (spec, cb) -> {
			ibCalls.incrementAndGet();
			cb.onParam("CBOE", 416904, "SPXW", "100", Collections.singleton("20261224"), Collections.singleton(5000.0));
			cb.onEnd(true);
			return 504;
		});
		Assert.assertEquals(3, ibCalls.get());
		Assert.assertEquals("SPXW", JSON.parseArray(written.get(6L)).getJSONObject(0).getString("tradingClass"));
	}

	private static void assertInvalid(JSONObject json) {
		try {
			SecDefOptParamsHandler.parseAndValidate(json);
			Assert.fail("Expected IllegalArgumentException for " + json);
		} catch (IllegalArgumentException expected) {
			// expected
		}
	}
}
