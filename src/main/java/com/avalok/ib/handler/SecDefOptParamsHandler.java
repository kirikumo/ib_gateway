package com.avalok.ib.handler;

import static com.bitex.util.DebugUtil.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.avalok.ib.IBContract;
import com.avalok.ib.controller.IBApiController;
import com.bitex.util.Redis;

public class SecDefOptParamsHandler {
	public static final String REDIS_KEY_PREFIX = "IBGateway:ReqIdSecDefOptParams:";
	public static final int REDIS_TTL_SECONDS = 300;

	private static final Set<String> ALLOWED_UNDERLYING_SEC_TYPES =
			Collections.unmodifiableSet(new HashSet<>(Arrays.asList("STK", "IND", "FUT")));

	public static final class QuerySpec {
		public final String underlyingSymbol;
		public final String underlyingSecType;
		public final int underlyingConId;
		public final String futFopExchange;

		QuerySpec(String underlyingSymbol, String underlyingSecType, int underlyingConId, String futFopExchange) {
			this.underlyingSymbol = underlyingSymbol;
			this.underlyingSecType = underlyingSecType;
			this.underlyingConId = underlyingConId;
			this.futFopExchange = futFopExchange;
		}

		public String queryKey() {
			return underlyingSecType + "|" + underlyingSymbol + "|" + underlyingConId + "|" + futFopExchange;
		}
	}

	public static final class Collector {
		private final JSONArray entries = new JSONArray();

		public synchronized void add(String exchange, int underlyingConId, String tradingClass,
				String multiplier, Set<String> expirations, Set<Double> strikes) {
			entries.add(toParamJson(exchange, underlyingConId, tradingClass, multiplier, expirations, strikes));
		}

		public synchronized boolean isEmpty() {
			return entries.isEmpty();
		}

		public synchronized String toJsonString() {
			return JSON.toJSONString(entries);
		}
	}

	public static QuerySpec parseAndValidate(JSONObject cmdJson) {
		if (cmdJson == null) {
			throw new IllegalArgumentException("FIND_SEC_DEF_OPT_PARAMS missing request payload");
		}
		String symbol = cmdJson.getString("underlyingSymbol");
		if (symbol == null || symbol.trim().isEmpty()) {
			throw new IllegalArgumentException("FIND_SEC_DEF_OPT_PARAMS missing underlyingSymbol");
		}
		String secType = cmdJson.getString("underlyingSecType");
		if (secType == null || secType.trim().isEmpty()) {
			throw new IllegalArgumentException("FIND_SEC_DEF_OPT_PARAMS missing underlyingSecType");
		}
		String normSecType = secType.trim().toUpperCase();
		if (!ALLOWED_UNDERLYING_SEC_TYPES.contains(normSecType)) {
			throw new IllegalArgumentException(
					"FIND_SEC_DEF_OPT_PARAMS invalid underlyingSecType: " + secType + " (expected STK, IND, or FUT)");
		}
		Integer conId = cmdJson.getInteger("underlyingConId");
		if (conId == null || conId <= 0) {
			throw new IllegalArgumentException("FIND_SEC_DEF_OPT_PARAMS missing or invalid underlyingConId");
		}
		String futFopExchange = cmdJson.getString("futFopExchange");
		String normExchange = futFopExchange == null ? "" : futFopExchange.trim();
		return new QuerySpec(symbol.trim(), normSecType, conId, normExchange);
	}

	static JSONObject toParamJson(String exchange, int underlyingConId, String tradingClass,
			String multiplier, Set<String> expirations, Set<Double> strikes) {
		JSONObject j = new JSONObject();
		j.put("exchange", exchange == null ? "" : exchange);
		j.put("underlyingConId", underlyingConId);
		j.put("tradingClass", tradingClass == null ? "" : tradingClass);
		j.put("multiplier", IBContract.normalizeMultiplier(multiplier));

		List<String> sortedExpirations = new ArrayList<>();
		if (expirations != null) {
			for (String exp : expirations) {
				if (exp != null) {
					sortedExpirations.add(exp);
				}
			}
			Collections.sort(sortedExpirations);
		}
		j.put("expirations", sortedExpirations);

		List<Double> sortedStrikes = new ArrayList<>();
		if (strikes != null) {
			for (Double strike : strikes) {
				if (strike != null) {
					sortedStrikes.add(strike);
				}
			}
			Collections.sort(sortedStrikes);
		}
		j.put("strikes", sortedStrikes);
		return j;
	}

	public interface SecDefOptParamsDispatcher {
		int request(QuerySpec spec, IBApiController.TrackedSecDefOptParamsCallback callback);
	}

	public static int executeQuery(JSONObject cmdJson, long reqId, boolean connected,
			RedisQueryCoordinator coordinator, SecDefOptParamsDispatcher dispatcher) throws Exception {
		QuerySpec spec;
		try {
			spec = parseAndValidate(cmdJson);
		} catch (Exception e) {
			coordinator.writeEmpty(reqId);
			throw e;
		}
		if (!connected) {
			coordinator.writeEmpty(reqId);
			throw new IllegalStateException("IB gateway is not connected");
		}
		return coordinator.submit(spec.queryKey(), reqId, completion -> {
			Collector collector = new Collector();
			int apiReqId = dispatcher.request(spec, new IBApiController.TrackedSecDefOptParamsCallback() {
				@Override
				public void onParam(String exchange, int underlyingConId, String tradingClass,
						String multiplier, Set<String> expirations, Set<Double> strikes) {
					collector.add(exchange, underlyingConId, tradingClass, multiplier, expirations, strikes);
				}

				@Override
				public void onEnd(boolean success) {
					boolean cacheable = success && !collector.isEmpty();
					String payload = success ? collector.toJsonString() : RedisQueryCoordinator.EMPTY_ARRAY_JSON;
					completion.complete(payload, cacheable);
				}
			});
			if (apiReqId < 0) {
				throw new IllegalStateException("IB gateway is not connected");
			}
			return apiReqId;
		});
	}

	public static void writeResult(long reqId, String jsonArray) {
		String key = REDIS_KEY_PREFIX + reqId;
		log("Redis -> " + key);
		Redis.setex(key, REDIS_TTL_SECONDS, jsonArray);
	}
}
