package com.avalok.ib;

import static com.bitex.util.DebugUtil.*;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.avalok.ib.controller.BaseIBController;
import com.avalok.ib.controller.IBApiController;
import com.avalok.ib.handler.*;
import com.avalok.ib.rm.RedisRmStore;
import com.avalok.ib.rm.RmAccountCycle;
import com.avalok.ib.rm.RmAccountFeed;
import com.avalok.ib.rm.RmConnectionPulse;
import com.avalok.ib.rm.RmOrderFeed;
import com.avalok.ib.rm.RmStore;
import com.bitex.util.DailyLog;
import com.bitex.util.Redis;

import com.ib.client.*;
import com.ib.client.Types.*;

import com.ib.controller.AccountSummaryTag;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPubSub;

import java.util.ArrayList;

public class GatewayController extends BaseIBController {
	public static void main(String[] args) throws Exception {
		DailyLog.install();
		if (Redis.connectivityTest() == false)
			systemAbort("Seems redis does not work properlly");
		new GatewayController().listenCommand();
	}

	private final String ackChannel;

	private final RmStore rmStore;
	private final RmAccountFeed rmAccountFeed;
	private final RmOrderFeed rmOrderFeed;
	private final RmConnectionPulse rmPulse;
	private final RmAccountCycle rmAccountCycle;
	private final RedisQueryCoordinator contractQueryCoordinator =
			new RedisQueryCoordinator(ContractDetailsHandler::writeDetailListJson);
	private final RedisQueryCoordinator secDefOptParamsCoordinator =
			new RedisQueryCoordinator(SecDefOptParamsHandler::writeResult);

	public GatewayController() {
		rmStore = new RedisRmStore();
		rmAccountFeed = new RmAccountFeed(rmStore);
		rmOrderFeed = new RmOrderFeed(rmStore);
		rmPulse = new RmConnectionPulse();
		rmAccountCycle = new RmAccountCycle();
		accountMVHandler.setRmFeed(rmAccountFeed);
		orderCacheHandler.setRmOrderFeed(rmOrderFeed);
		IBApiController.setRawOrderStatusListener(orderCacheHandler::onRawOrderStatus);

		ContractDetailsHandler.GW_CONTROLLER = this;
		MarketRuleHandler.GW_CONTROLLER = this;
//		AccountMVHandler.GW_CONTROLLER = this;

		Runtime.getRuntime().addShutdownHook(new Thread() {
			public void run() {
				failPendingQueries();
				orderCacheHandler.teardownOMS("Shutting down");
//				teardownListenOrder();
			}
		});
		// Keep updating working status '[true, timestamp]' in
		// Redis/IBGateway:{name}:status every second.
		// If this status goes wrong, all other data could not be trusted.
		long liveStatusInvertal = 1000;
		ackChannel = "IBGateway:" + _name + ":ACK";
		new Timer("GatewayControllerLiveStatusWriter").scheduleAtFixedRate(new TimerTask() {
			@Override
			public void run() {
				String statusJson = rmPulse.tick(System.currentTimeMillis(), isRealConnected(), isConnected(), name(), rmStore);
				Redis.pub(ackChannel, statusJson);
			}
		}, 0, liveStatusInvertal);
		new Timer("GatewayControllerAccountMVRefresh", true).scheduleAtFixedRate(new TimerTask() {
			@Override
			public void run() {
				if (!isConnected() || accList == null || _apiController == null)
					return;
				subscribeAccountMV();
			}
		}, ACCOUNT_MV_REFRESH_MS, ACCOUNT_MV_REFRESH_MS);
	}

	////////////////////////////////////////////////////////////////
	// Market depth data module, ridiculous limitation here:
	// Max number (3) of market depth requests has been reached
	////////////////////////////////////////////////////////////////
	private ConcurrentHashMap<String, DeepMktDataHandler> _depthTasks = new ConcurrentHashMap<>();
	private ConcurrentHashMap<Integer, String> _depthTaskByReqID = new ConcurrentHashMap<>();
	private ConcurrentHashMap<String, Set<String>> _depthShareHost = new ConcurrentHashMap<>();
	private final boolean isSmartDepth = false;
	private String CACHE_SUB_TOP_KEY = "IBGateway:SubTop:" + _name ;
	private String CACHE_SUB_DEPTH_KEY = "IBGateway:SubDepth:" + _name ;
	private static class ReqData {
		String key;
		String hostName;
		ReqData(String _key, String _hostName){
			key = _key;
			hostName = _hostName;
		}
	}

	enum SubState {
		SUCCESS, ERROR
	}
	private static class SubData {
		int apiId;
		SubState state;
		SubData(int _apiId, SubState _state){
			apiId = _apiId;
			state = _state;
		}
	}
	private final ConcurrentHashMap<String, SubData> subDataTopKeyMap = new ConcurrentHashMap<>();
	private final ConcurrentHashMap<String, SubData> subDataDepthKeyMap = new ConcurrentHashMap<>();
	private final ConcurrentHashMap<Integer, ReqData> apiIdReqDataMap = new ConcurrentHashMap<>();
	private final Object mktDataSubLock = new Object();
	private volatile IBApiController mktDataTypeController = null;

	private void ensureDelayedMarketDataType(boolean force) {
		IBApiController api = _apiController;
		if (api == null || !isConnected())
			return;
		if (force || mktDataTypeController != api) {
			api.reqMktDataType(MarketDataType.DELAYED);
			mktDataTypeController = api;
		}
	}

	private void cacheSubKey(String cacheKey, String name, String value) {
//		value: "1" == success, "2" == error
		Redis.exec(new Consumer<Jedis>() {
			@Override
			public void accept(Jedis t) {
				log("cache: " + cacheKey + " | "+ name + " | "+ value);
				t.hset(cacheKey, name, value);
			}
		});
	}

	private void delCacheSubKey(String cacheKey, String name) {
		Redis.exec(new Consumer<Jedis>() {
			@Override
			public void accept(Jedis t) {
				log("del: " + cacheKey + " | "+ name );
				t.hdel(cacheKey, name);
			}
		});
	}

	private void cleanCacheSubPair() {
		Redis.exec(new Consumer<Jedis>() {
			@Override
			public void accept(Jedis t) {
				t.del(CACHE_SUB_DEPTH_KEY, CACHE_SUB_TOP_KEY);
			}
		});
	}

	private void handleSubscribeError(int id) {
		final String ErrorFlag = "2";
		synchronized (mktDataSubLock) {
			if (apiIdReqDataMap.containsKey(id)) {
				ReqData reqData = apiIdReqDataMap.get(id);
				String key = reqData.key;
				String hostName = reqData.hostName;

				SubData depthData = subDataDepthKeyMap.get(key);
				if (depthData != null && depthData.apiId == id) {
					depthData.state = SubState.ERROR;
					cacheSubKey(CACHE_SUB_DEPTH_KEY, key, ErrorFlag);
					if (hostName != null && _depthShareHost.containsKey(key) && _depthShareHost.get(key).contains(hostName)) {
						_depthShareHost.get(key).remove(hostName);
					}
				}
				SubData topData = subDataTopKeyMap.get(key);
				if (topData != null && topData.apiId == id) {
					topData.state = SubState.ERROR;
					cacheSubKey(CACHE_SUB_TOP_KEY, key, ErrorFlag);
					if (hostName != null && _topShareHost.containsKey(key) && _topShareHost.get(key).contains(hostName)) {
						_topShareHost.get(key).remove(hostName);
					}
				}
			}
		}
	}

	private void rebindReqId(ConcurrentHashMap<String, SubData> subDataMap,
			ConcurrentHashMap<String, Set<String>> shareHostMap, String jobKey, int newQid) {
		String hostName = null;
		SubData oldData = subDataMap.get(jobKey);
		if (oldData != null) {
			ReqData oldReq = apiIdReqDataMap.remove(oldData.apiId);
			if (oldReq != null)
				hostName = oldReq.hostName;
		}
		Set<String> hosts = shareHostMap.get(jobKey);
		if (hosts != null && !hosts.isEmpty() && (hostName == null || !hosts.contains(hostName)))
			hostName = hosts.iterator().next();
		apiIdReqDataMap.put(newQid, new ReqData(jobKey, hostName));
		subDataMap.put(jobKey, new SubData(newQid, SubState.SUCCESS));
	}

	private int subscribeDepthData(IBContract contract, double sizeMultiplier) {
		// String jobKey = contract.pair();
		String jobKey = contract.exchange() + ":" + contract.pair();
		// if (_depthTasks.get(jobKey) != null) {
		// 	err("Task dulicated, skip subscribing depth data " + jobKey);
		// 	return 0;
		// }

		log("Subscribe depth data for " + jobKey + ", exchange: " + contract.exchange());
		int numOfRows = 10;
		DeepMktDataHandler handler = new DeepMktDataHandler(contract, _name, sizeMultiplier, true);
		_apiController.reqDeepMktData(contract, numOfRows, isSmartDepth, handler);
		int qid = _apiController.lastReqId();
		_depthTaskByReqID.put(qid, jobKey); // reference for error msg
		_depthTasks.put(jobKey, handler);
//		cacheSubKey(CACHE_SUB_DEPTH_KEY, jobKey, "1");
		return qid;
	}

//	private int subscribeDepthDataAndMarkHost(IBContract contract, String hostName) {
//		// String jobKey = contract.pair();
//		String jobKey = contract.exchange() + ":" + contract.pair();
//		if (_depthShareHost.containsKey(jobKey)) {
//			int _qid = 0;
//			if (!_depthShareHost.get(jobKey).contains(hostName)) {
//				_qid = subscribeDepthData(contract);
//				_depthShareHost.get(jobKey).add(hostName);
//			}
//			cacheSubKey(CACHE_SUB_DEPTH_KEY, jobKey);
//			return _qid;
//		}
//		int qid = subscribeDepthData(contract);
//		List<String> hostList = new ArrayList<>();
//		hostList.add(hostName);
//		_depthShareHost.put(jobKey, hostList);
//		return qid;
//	}

	private int subscribeDepthDataAndMarkHost(IBContract contract, String hostName) {
		if (!isRealConnected()) return 0;

		JSONObject contractDetail = ContractDetailsHandler.findDetails(contract);
		if (contractDetail == null) return 0;

		String jobKey = contract.exchange() + ":" + contract.pair();
		synchronized (mktDataSubLock) {
			if (!isRealConnected()) return 0;
			shareHostSet(_depthShareHost, jobKey).add(hostName);

			// Reuse active stream so concurrent subscribers do not cancel and reopen TWS requests mid-negotiation.
			SubData existing = subDataDepthKeyMap.get(jobKey);
			if (_depthTasks.containsKey(jobKey) && existing != null && existing.state == SubState.SUCCESS) {
				cacheSubKey(CACHE_SUB_DEPTH_KEY, jobKey, "1");
				log("Reuse active depth data subscription for " + jobKey + ", reqId " + existing.apiId);
				return existing.apiId;
			}

			ensureDelayedMarketDataType(false);
			unsubscribeDepthData(contract);
			int qid = subscribeDepthData(contract, sizeMultiplierOf(contractDetail));
			cacheSubKey(CACHE_SUB_DEPTH_KEY, jobKey, "1");

//			remove cache qid data before mark new qid data
			if (subDataDepthKeyMap.containsKey(jobKey)) {
				SubData data = subDataDepthKeyMap.get(jobKey);
				apiIdReqDataMap.remove(data.apiId);
			}
			apiIdReqDataMap.put(qid, new ReqData(jobKey, hostName));
			subDataDepthKeyMap.put(jobKey, new SubData(qid, SubState.SUCCESS));

			return qid;
		}
	}

	private int unsubscribeDepthData(IBContract contract) {
		synchronized (mktDataSubLock) {
			// String jobKey = contract.pair();
			String jobKey = contract.exchange() + ":" + contract.pair();
			DeepMktDataHandler handler = _depthTasks.get(jobKey);
			if (_depthTasks.get(jobKey) == null) {
				err("Task not exist, skip canceling depth data " + jobKey);
				return 0;
			}
			log("Cancel depth data for " + jobKey);
			_apiController.cancelDeepMktData(isSmartDepth, handler);
			int qid = _apiController.lastReqId();
			_depthTasks.remove(jobKey);
			return qid;
		}
	}

	private int unsubscribeDepthDataAndMarkHost(IBContract contract, String hostName) {
		// String jobKey = contract.pair();
		String jobKey = contract.exchange() + ":" + contract.pair();
		synchronized (mktDataSubLock) {
			int qid = 0;
			Set<String> depthHosts = _depthShareHost.get(jobKey);
			if (depthHosts != null) depthHosts.remove(hostName);

			if (depthHosts == null || depthHosts.isEmpty()) {
				if (subDataDepthKeyMap.containsKey(jobKey)) {
					SubData data = subDataDepthKeyMap.remove(jobKey);
					apiIdReqDataMap.remove(data.apiId);
				}
				qid = unsubscribeDepthData(contract);
				_depthShareHost.remove(jobKey);
				delCacheSubKey(CACHE_SUB_DEPTH_KEY, jobKey);
			}
			return qid;
		}
	}

	////////////////////////////////////////////////////////////////
	// Market top data module
	////////////////////////////////////////////////////////////////

	private ConcurrentHashMap<String, TopMktDataHandler> _topTasks = new ConcurrentHashMap<>();
	private ConcurrentHashMap<String, OptionTopMktDataHandler> _optionTopTasks = new ConcurrentHashMap<>();
	private ConcurrentHashMap<Integer, String> _topTaskByReqID = new ConcurrentHashMap<>();
	private ConcurrentHashMap<String, Set<String>> _topShareHost = new ConcurrentHashMap<>();

	private Set<String> shareHostSet(ConcurrentHashMap<String, Set<String>> map, String jobKey) {
		return map.computeIfAbsent(jobKey, k -> ConcurrentHashMap.newKeySet());
	}

	/** Raw suggestedSizeIncrement from the contract JSON. Missing is 0; callers fall back when the product is 0. */
	private static double sizeMultiplierOf(JSONObject contractDetail) {
		if (contractDetail == null || contractDetail.get("suggestedSizeIncrement") == null)
			return 0;
		return contractDetail.getDoubleValue("suggestedSizeIncrement");
	}

	private static final Map<String, TopMktDataHandler.MarketRegion> EXCHANGE_REGION;
	private static final Set<String> US_TIMEZONES = Set.of(
			"US/EASTERN", "US/CENTRAL", "US/MOUNTAIN", "US/PACIFIC", "US/ALASKA", "US/HAWAII",
			"AMERICA/NEW_YORK", "AMERICA/CHICAGO", "AMERICA/DENVER", "AMERICA/LOS_ANGELES", "AMERICA/PHOENIX");
	private static final Set<String> CA_TIMEZONES = Set.of(
			"AMERICA/TORONTO", "AMERICA/VANCOUVER", "AMERICA/MONTREAL",
			"AMERICA/EDMONTON", "AMERICA/WINNIPEG", "AMERICA/HALIFAX");
	private static final Set<String> HK_APAC_TIMEZONES = Set.of(
			"ASIA/HONG_KONG", "ASIA/SHANGHAI", "ASIA/CHONGQING", "ASIA/SINGAPORE",
			"ASIA/TAIPEI", "ASIA/SEOUL", "ASIA/KOLKATA", "ASIA/CALCUTTA",
			"ASIA/BANGKOK", "ASIA/JAKARTA", "ASIA/KUALA_LUMPUR", "ASIA/MANILA", "ASIA/HO_CHI_MINH");
	private static final Set<String> EU_TIMEZONES = Set.of(
			"MET", "CET", "GMT", "BST", "WET", "EET");
	static {
		Map<String, TopMktDataHandler.MarketRegion> m = new HashMap<>();
		registerExchanges(m, TopMktDataHandler.MarketRegion.US,
				"NYSE", "NASDAQ", "ISLAND", "ARCA", "AMEX", "BATS", "BYX", "EDGX", "EDGA",
				"IEX", "MEMX", "PSX", "BEX", "CHX", "NYSENAT", "LTSE", "DRCTEDGE", "EDGEA",
				"PEARL", "PINK", "OTCBB", "VALUE",
				"CBOE", "CBOE2", "OPRA", "NASDAQOM", "NASDAQBX", "PHLX", "ISE", "BOX",
				"MIAX", "GEMINI", "MERCURY", "EMERALD", "PSE", "SAPPHIRE",
				"CME", "CBOT", "ECBOT", "NYMEX", "COMEX", "CFE", "ICEUS", "NYBOT", "GLOBEX", "CMECRYPTO", "PAXOS");
		registerExchanges(m, TopMktDataHandler.MarketRegion.CA,
				"TSE", "VENTURE", "CDE", "PURE", "OMEGA", "CHIXCA", "ALPHA", "LYNX", "MATCHNOW", "AEQUITAS", "NEO");
		registerExchanges(m, TopMktDataHandler.MarketRegion.HK_APAC,
				"SEHK", "HKFE", "SEHKNTL", "SEHKSZSE", "SEHKSTAR", "SGX",
				"KSE", "NSE", "BSE", "TWSE", "TAIFEX", "SHSE", "SZSE");
		registerExchanges(m, TopMktDataHandler.MarketRegion.JP,
				"TSEJ", "OSE.JPN", "CHIXJ", "JAPANNEXT", "SBSH");
		registerExchanges(m, TopMktDataHandler.MarketRegion.AU,
				"ASX", "SNFE", "CHIXAU", "ASXCEN");
		registerExchanges(m, TopMktDataHandler.MarketRegion.EU,
				"EUREX", "DTB", "SOFFEX", "LSE", "LSEETF", "IBIS", "IBIS2", "FWB", "FWB2",
				"SWB", "SWB2", "GETTEX", "GETTEX2", "SBF", "MONEP", "AEB", "FTA",
				"BVME", "IDEM", "BM", "MEFFRV", "SWX", "VIRTX", "ICEEU", "LIFFE",
				"SFB", "OMS", "OMXNO", "OSE", "HEX", "CPH", "VSE", "WSE", "PRA",
				"BUX", "ENEXT.BE", "LISB", "TRQXEN", "CHIXEN", "BATEEN", "DXEDE", "TGATE");
		EXCHANGE_REGION = Collections.unmodifiableMap(m);
	}

	private static void registerExchanges(Map<String, TopMktDataHandler.MarketRegion> map,
			TopMktDataHandler.MarketRegion region, String... exchanges) {
		for (String exch : exchanges)
			map.put(exch, region);
	}

	private static TopMktDataHandler.MarketRegion regionOfExchange(String rawExchange) {
		if (rawExchange == null)
			return null;
		String exch = rawExchange.trim().toUpperCase(Locale.ROOT);
		if (exch.isEmpty() || "SMART".equals(exch) || "IDEALPRO".equals(exch) || "FXCONV".equals(exch))
			return null;
		return EXCHANGE_REGION.get(exch);
	}

	private static TopMktDataHandler.MarketRegion regionOfTimezone(String rawTz) {
		if (rawTz == null)
			return null;
		String tz = rawTz.trim().toUpperCase(Locale.ROOT);
		if (tz.isEmpty())
			return null;
		if ("ASIA/TOKYO".equals(tz) || "JAPAN".equals(tz))
			return TopMktDataHandler.MarketRegion.JP;
		if (tz.startsWith("AUSTRALIA/"))
			return TopMktDataHandler.MarketRegion.AU;
		if (HK_APAC_TIMEZONES.contains(tz))
			return TopMktDataHandler.MarketRegion.HK_APAC;
		if (tz.startsWith("EUROPE/") || EU_TIMEZONES.contains(tz))
			return TopMktDataHandler.MarketRegion.EU;
		if (tz.startsWith("CANADA/") || CA_TIMEZONES.contains(tz))
			return TopMktDataHandler.MarketRegion.CA;
		if (tz.startsWith("US/") || US_TIMEZONES.contains(tz))
			return TopMktDataHandler.MarketRegion.US;
		return null;
	}

	// Priority: direct non-SMART exchange -> primaryExch -> non-conflicting validExchanges -> timeZoneId -> UNKNOWN.
	static TopMktDataHandler.MarketRegion classifyMarketRegion(IBContract contract, JSONObject contractDetail) {
		if (contract != null) {
			TopMktDataHandler.MarketRegion byDirect = regionOfExchange(contract.exchange());
			if (byDirect != null)
				return byDirect;
			TopMktDataHandler.MarketRegion byPrimary = regionOfExchange(contract.primaryExch());
			if (byPrimary != null)
				return byPrimary;
		}
		if (contractDetail != null) {
			JSONObject detailContract = contractDetail.getJSONObject("contract");
			if (detailContract != null) {
				TopMktDataHandler.MarketRegion byDetailPrimary = regionOfExchange(detailContract.getString("primaryExch"));
				if (byDetailPrimary != null)
					return byDetailPrimary;
			}
			String validExchanges = contractDetail.getString("validExchanges");
			if (validExchanges != null && !validExchanges.isEmpty()) {
				TopMktDataHandler.MarketRegion candidate = null;
				boolean conflict = false;
				for (String token : validExchanges.split(",")) {
					TopMktDataHandler.MarketRegion reg = regionOfExchange(token);
					if (reg == null)
						continue;
					if (candidate == null) {
						candidate = reg;
					} else if (candidate != reg) {
						conflict = true;
						break;
					}
				}
				if (!conflict && candidate != null)
					return candidate;
			}
			TopMktDataHandler.MarketRegion byTz = regionOfTimezone(contractDetail.getString("timeZoneId"));
			if (byTz != null)
				return byTz;
		}
		return TopMktDataHandler.MarketRegion.UNKNOWN;
	}

	private int subscribeTopData(IBContract contract, double sizeMultiplier, TopMktDataHandler.MarketRegion marketRegion) {
		// String jobKey = contract.pair();
		String jobKey = contract.exchange() + ":" + contract.pair();
		boolean isOptType = contract.secType() == SecType.OPT || contract.secType() == SecType.FOP;
		String genericTickList = "";
		boolean broadcastTop = true, broadcastTick = true;
		boolean snapshot = false, regulatorySnapshot = false;

		if (isOptType) {
			log("Subscribe option top data for " + jobKey + ", exchange: " + contract.exchange());
			OptionTopMktDataHandler handler = new OptionTopMktDataHandler(contract, _name, broadcastTop, broadcastTick, marketRegion);
			handler.setMktCacheKey(CACHE_SUB_TOP_KEY + ":" + contract.exchange() + ":" + contract.pair() + ":mkt");
			_optionTopTasks.put(jobKey, handler);
			_apiController.reqOptionMktData(contract, genericTickList, snapshot, regulatorySnapshot, handler);
		} else {
			log("Subscribe top data for " + jobKey + ", exchange: " + contract.exchange());
			TopMktDataHandler handler = new TopMktDataHandler(contract, _name, sizeMultiplier, broadcastTop, broadcastTick, marketRegion);
			handler.setMktCacheKey(CACHE_SUB_TOP_KEY + ":" + contract.exchange() + ":" + contract.pair() + ":mkt");
			// See <Generic tick required> at
			// https://interactivebrokers.github.io/tws-api/tick_types.html
			_topTasks.put(jobKey, handler);
			_apiController.reqTopMktData(contract, genericTickList, snapshot, regulatorySnapshot, handler);
		}
		int qid = _apiController.lastReqId();
		_topTaskByReqID.put(qid, jobKey); // reference for error msg
		return qid;
	}

	private int subscribeTopDataAndMarkHost(IBContract contract, String hostName) {
		if (!isRealConnected()) return 0;
		String jobKey = contract.exchange() + ":" + contract.pair();

		JSONObject contractDetail = ContractDetailsHandler.findDetails(contract);
		if (contractDetail == null) return 0;

		TopMktDataHandler.MarketRegion marketRegion = classifyMarketRegion(contract, contractDetail);
		synchronized (mktDataSubLock) {
			if (!isRealConnected()) return 0;
			shareHostSet(_topShareHost, jobKey).add(hostName);

			// Reuse active stream so concurrent subscribers do not cancel and reopen TWS requests mid-negotiation.
			boolean isOptType = contract.secType() == SecType.OPT || contract.secType() == SecType.FOP;
			boolean hasActiveTask = isOptType ? _optionTopTasks.containsKey(jobKey) : _topTasks.containsKey(jobKey);
			SubData existing = subDataTopKeyMap.get(jobKey);
			if (hasActiveTask && existing != null && existing.state == SubState.SUCCESS) {
				cacheSubKey(CACHE_SUB_TOP_KEY, jobKey, "1");
				log("Reuse active top data subscription for " + jobKey + ", reqId " + existing.apiId);
				return existing.apiId;
			}

			ensureDelayedMarketDataType(false);
			unsubscribeTopData(contract);
			int qid = subscribeTopData(contract, sizeMultiplierOf(contractDetail), marketRegion);
			cacheSubKey(CACHE_SUB_TOP_KEY, jobKey, "1");

//			remove cache qid data before mark new qid data
			if (subDataTopKeyMap.containsKey(jobKey)) {
				SubData data = subDataTopKeyMap.get(jobKey);
				apiIdReqDataMap.remove(data.apiId);
			}
			apiIdReqDataMap.put(qid, new ReqData(jobKey, hostName));
			subDataTopKeyMap.put(jobKey, new SubData(qid, SubState.SUCCESS));

			return qid;
		}
	}


	private int unsubscribeTopData(IBContract contract) {
		synchronized (mktDataSubLock) {
			// String jobKey = contract.pair();
			String jobKey = contract.exchange() + ":" + contract.pair();
			boolean isOptType = contract.secType() == SecType.OPT || contract.secType() == SecType.FOP;
			if (isOptType && _optionTopTasks.get(jobKey) == null) {
				err("Task not exist, skip canceling option top data " + jobKey);
				return 0;
			} else if (!isOptType && _topTasks.get(jobKey) == null) {
				err("Task not exist, skip canceling top data " + jobKey);
				return 0;
			}

			if (isOptType) {
				OptionTopMktDataHandler optHandler = _optionTopTasks.get(jobKey);
				optHandler.close();
				log("Cancel option top data for " + jobKey);
				// _apiController.cancelTopMktData(optHandler);
				_apiController.cancelOptionTopMktData(optHandler);
				_optionTopTasks.remove(jobKey);
			} else {
				TopMktDataHandler handler = _topTasks.get(jobKey);
				handler.close();
				log("Cancel top data for " + jobKey);
				_apiController.cancelTopMktData(handler);
				_topTasks.remove(jobKey);
			}
			int qid = _apiController.lastReqId();
			return qid;
		}
	}
	int unsubscribeTopDataAndMarkHost(IBContract contract, String hostName) {
		// String jobKey = contract.pair();
		String jobKey = contract.exchange() + ":" + contract.pair();
		synchronized (mktDataSubLock) {
			int qid = 0;
			Set<String> topHosts = _topShareHost.get(jobKey);
			if (topHosts != null) topHosts.remove(hostName);

			if (topHosts == null || topHosts.isEmpty()) {
				if (subDataTopKeyMap.containsKey(jobKey)) {
					SubData data = subDataTopKeyMap.remove(jobKey);
					apiIdReqDataMap.remove(data.apiId);
				}
				qid = unsubscribeTopData(contract);
				_topShareHost.remove(jobKey);
				delCacheSubKey(CACHE_SUB_TOP_KEY, jobKey);
			}
			return qid;
		}
	}


	// private int snapshotData(IBContract contract) {
	// 	if (!isRealConnected()) return 0;

	// 	JSONObject contractDetail = ContractDetailsHandler.findDetails(contract);
	// 	if (contractDetail == null) return 0;

	// 	long sizeMultiplier = contractDetail.getLongValue("suggestedSizeIncrement");

	// 	unsubscribeTopData(contract);
	// 	int qid = subscribeTopData(contract, sizeMultiplier, true);

	// 	return qid;
	// }

	private boolean resubscribeOneDepth(DeepMktDataHandler h) {
		synchronized (mktDataSubLock) {
			if (!isConnected() || _apiController == null)
				return false;
			IBContract contract = h.contract();
			String jobKey = contract.exchange() + ":" + contract.pair();
			Set<String> hosts = _depthShareHost.get(jobKey);
			if (_depthTasks.get(jobKey) != h || hosts == null || hosts.isEmpty())
				return false;
			unsubscribeDepthData(contract);
			int qid = subscribeDepthData(contract, h.getSizeMultiplier());
			rebindReqId(subDataDepthKeyMap, _depthShareHost, jobKey, qid);
			cacheSubKey(CACHE_SUB_DEPTH_KEY, jobKey, "1");
			return true;
		}
	}

	private boolean resubscribeOneTop(TopMktDataHandler h) {
		synchronized (mktDataSubLock) {
			if (!isConnected() || _apiController == null)
				return false;
			IBContract contract = h.contract();
			String jobKey = contract.exchange() + ":" + contract.pair();
			Set<String> hosts = _topShareHost.get(jobKey);
			if (_topTasks.get(jobKey) != h || hosts == null || hosts.isEmpty())
				return false;
			unsubscribeTopData(contract);
			int qid = subscribeTopData(contract, h.getSizeMultiplier(), h.marketRegion());
			rebindReqId(subDataTopKeyMap, _topShareHost, jobKey, qid);
			cacheSubKey(CACHE_SUB_TOP_KEY, jobKey, "1");
			return true;
		}
	}

	private boolean resubscribeOneOptionTop(OptionTopMktDataHandler h) {
		synchronized (mktDataSubLock) {
			if (!isConnected() || _apiController == null)
				return false;
			IBContract contract = h.contract();
			String jobKey = contract.exchange() + ":" + contract.pair();
			Set<String> hosts = _topShareHost.get(jobKey);
			if (_optionTopTasks.get(jobKey) != h || hosts == null || hosts.isEmpty())
				return false;
			unsubscribeTopData(contract);
			int qid = subscribeTopData(contract, 1.0, h.marketRegion());
			rebindReqId(subDataTopKeyMap, _topShareHost, jobKey, qid);
			cacheSubKey(CACHE_SUB_TOP_KEY, jobKey, "1");
			return true;
		}
	}

	private void resubscribeDepthOnly() {
		DeepMktDataHandler[] depthTargets;
		synchronized (mktDataSubLock) {
			if (!isConnected() || _apiController == null)
				return;
			depthTargets = _depthTasks.values().toArray(new DeepMktDataHandler[0]);
			if (depthTargets.length == 0)
				return;
			ensureDelayedMarketDataType(true);
		}
		info("Re-subscribe all depth data");
		for (int i = 0; i < depthTargets.length; i++) {
			if (!isConnected() || _apiController == null)
				return;
			boolean sent = resubscribeOneDepth(depthTargets[i]);
			if (sent && i + 1 < depthTargets.length)
				sleep(RESUB_PACING_MS);
		}
	}

	private void restartMarketData() {
		DeepMktDataHandler[] depthTargets;
		TopMktDataHandler[] topTargets;
		OptionTopMktDataHandler[] optionTargets;
		synchronized (mktDataSubLock) {
			if (!isConnected() || _apiController == null)
				return;
			depthTargets = _depthTasks.values().toArray(new DeepMktDataHandler[0]);
			topTargets = _topTasks.values().toArray(new TopMktDataHandler[0]);
			optionTargets = _optionTopTasks.values().toArray(new OptionTopMktDataHandler[0]);
			ensureDelayedMarketDataType(true);
		}
		int remaining = depthTargets.length + topTargets.length + optionTargets.length;
		info("Re-subscribe all depth data");
		for (DeepMktDataHandler h : depthTargets) {
			remaining--;
			if (!isConnected() || _apiController == null)
				return;
			if (resubscribeOneDepth(h) && remaining > 0)
				sleep(RESUB_PACING_MS);
		}
		info("Re-subscribe all top data");
		for (TopMktDataHandler h : topTargets) {
			remaining--;
			if (!isConnected() || _apiController == null)
				return;
			if (resubscribeOneTop(h) && remaining > 0)
				sleep(RESUB_PACING_MS);
		}
		info("Re-subscribe all option top data");
		for (OptionTopMktDataHandler h : optionTargets) {
			remaining--;
			if (!isConnected() || _apiController == null)
				return;
			if (resubscribeOneOptionTop(h) && remaining > 0)
				sleep(RESUB_PACING_MS);
		}
	}

	static final int RESUB_US_TOP = 1 << 0;
	static final int RESUB_US_OPT = 1 << 1;
	static final int RESUB_US_FUTURE = 1 << 2;
	static final int RESUB_CASH = 1 << 3;
	static final int RESUB_HK_APAC = 1 << 4;
	static final int RESUB_JP = 1 << 5;
	static final int RESUB_AU = 1 << 6;
	static final int RESUB_CA = 1 << 7;
	static final int RESUB_EU = 1 << 8;
	static final int RESUB_ALL_TOP = 1 << 9;
	private static final int RESUB_NON_US_REGIONS = RESUB_HK_APAC | RESUB_JP | RESUB_AU | RESUB_CA | RESUB_EU;
	private static final long RESUB_2104_DEBOUNCE_MS = 1500L;
	private static final long RESUB_PACING_MS = 30L;

	private final Object resub2104Lock = new Object();
	private final Timer resub2104Timer = new Timer("GatewayController2104Resub", true);
	private int pending2104Mask = 0;
	private long pending2104CutoffMs = 0L;
	private TimerTask pending2104Task = null;

	// Farm name is the suffix after "OK:".
	static String extractOkFarm(String errorMsg) {
		if (errorMsg == null)
			return null;
		int at = errorMsg.indexOf("OK:");
		if (at < 0)
			return null;
		String farm = errorMsg.substring(at + 3).trim();
		return farm.isEmpty() ? null : farm;
	}

	// Map each known farm to its asset and market region; unknown farms fall back to all top subscriptions.
	static int farmResubMask(String farm) {
		if ("usfarm".equals(farm) || "usfarm.nj".equals(farm))
			return RESUB_US_TOP;
		if ("usopt".equals(farm) || "usopt.nj".equals(farm))
			return RESUB_US_OPT;
		if ("usfuture".equals(farm) || "usfuture.nj".equals(farm))
			return RESUB_US_FUTURE;
		if ("cashfarm".equals(farm))
			return RESUB_CASH;
		if ("hfarm".equals(farm))
			return RESUB_HK_APAC;
		if ("jfarm".equals(farm))
			return RESUB_JP;
		if ("afarm".equals(farm))
			return RESUB_AU;
		if ("cafarm".equals(farm))
			return RESUB_CA;
		if ("eufarm".equals(farm) || "eufarmnj".equals(farm))
			return RESUB_EU;
		return RESUB_ALL_TOP;
	}

	private static boolean regionMatchesNonUsMask(TopMktDataHandler.MarketRegion region, int mask) {
		if ((mask & RESUB_NON_US_REGIONS) == 0)
			return false;
		// Avoid enum switch so javac does not emit a synthetic $SwitchMap inner class.
		if (region == null || region == TopMktDataHandler.MarketRegion.UNKNOWN)
			return true;
		if (region == TopMktDataHandler.MarketRegion.HK_APAC)
			return (mask & RESUB_HK_APAC) != 0;
		if (region == TopMktDataHandler.MarketRegion.JP)
			return (mask & RESUB_JP) != 0;
		if (region == TopMktDataHandler.MarketRegion.AU)
			return (mask & RESUB_AU) != 0;
		if (region == TopMktDataHandler.MarketRegion.CA)
			return (mask & RESUB_CA) != 0;
		if (region == TopMktDataHandler.MarketRegion.EU)
			return (mask & RESUB_EU) != 0;
		return false;
	}

	static boolean matchesTop(IBContract contract, TopMktDataHandler.MarketRegion region, int mask) {
		if ((mask & RESUB_ALL_TOP) != 0)
			return true;
		SecType secType = contract.secType();
		if (secType == SecType.CASH)
			return (mask & RESUB_CASH) != 0;
		boolean isUsOrUnknown = region == null
				|| region == TopMktDataHandler.MarketRegion.US
				|| region == TopMktDataHandler.MarketRegion.UNKNOWN;
		if (secType == SecType.FUT)
			return ((mask & RESUB_US_FUTURE) != 0 && isUsOrUnknown) || regionMatchesNonUsMask(region, mask);
		return ((mask & RESUB_US_TOP) != 0 && isUsOrUnknown) || regionMatchesNonUsMask(region, mask);
	}

	static boolean matchesOptionTop(IBContract contract, TopMktDataHandler.MarketRegion region, int mask) {
		if ((mask & RESUB_ALL_TOP) != 0)
			return true;
		SecType secType = contract.secType();
		boolean isUsOrUnknown = region == null
				|| region == TopMktDataHandler.MarketRegion.US
				|| region == TopMktDataHandler.MarketRegion.UNKNOWN;
		if (secType == SecType.FOP)
			return ((mask & RESUB_US_FUTURE) != 0 && isUsOrUnknown) || regionMatchesNonUsMask(region, mask);
		return ((mask & RESUB_US_OPT) != 0 && isUsOrUnknown) || regionMatchesNonUsMask(region, mask);
	}

	private void schedule2104Resubscribe(String errorMsg, long eventTimeMs) {
		String farm = extractOkFarm(errorMsg);
		if (farm == null)
			return;
		int mask = farmResubMask(farm);
		synchronized (resub2104Lock) {
			pending2104Mask |= mask;
			if (eventTimeMs > pending2104CutoffMs)
				pending2104CutoffMs = eventTimeMs;
			if (pending2104Task != null)
				pending2104Task.cancel();
			TimerTask task = new TimerTask() {
				@Override
				public void run() {
					flushPending2104Resubscribe(this);
				}
			};
			pending2104Task = task;
			resub2104Timer.schedule(task, RESUB_2104_DEBOUNCE_MS);
		}
	}

	private void flushPending2104Resubscribe(TimerTask task) {
		int mask;
		long cutoffMs;
		synchronized (resub2104Lock) {
			if (pending2104Task != task)
				return;
			mask = pending2104Mask;
			cutoffMs = pending2104CutoffMs;
			pending2104Mask = 0;
			pending2104CutoffMs = 0L;
			pending2104Task = null;
		}
		if (mask == 0)
			return;
		// Never nest resub2104Lock and mktDataSubLock.
		resubscribeTopByScope(mask, cutoffMs);
	}

	private void resubscribeTopByScope(int mask, long cutoffMs) {
		List<TopMktDataHandler> topTargets = new ArrayList<>();
		List<OptionTopMktDataHandler> optionTargets = new ArrayList<>();
		synchronized (mktDataSubLock) {
			if (!isConnected() || _apiController == null)
				return;
			for (TopMktDataHandler h : _topTasks.values()) {
				IBContract contract = h.contract();
				String jobKey = contract.exchange() + ":" + contract.pair();
				Set<String> hosts = _topShareHost.get(jobKey);
				if (h.subscribedAtMs() <= cutoffMs && matchesTop(contract, h.marketRegion(), mask)
						&& hosts != null && !hosts.isEmpty())
					topTargets.add(h);
			}
			for (OptionTopMktDataHandler h : _optionTopTasks.values()) {
				IBContract contract = h.contract();
				String jobKey = contract.exchange() + ":" + contract.pair();
				Set<String> hosts = _topShareHost.get(jobKey);
				if (h.subscribedAtMs() <= cutoffMs && matchesOptionTop(contract, h.marketRegion(), mask)
						&& hosts != null && !hosts.isEmpty())
					optionTargets.add(h);
			}
			if (topTargets.isEmpty() && optionTargets.isEmpty())
				return;
			ensureDelayedMarketDataType(true);
		}
		int remaining = topTargets.size() + optionTargets.size();
		if (!topTargets.isEmpty()) {
			info("Re-subscribe top data opened before 2104 OK");
			for (TopMktDataHandler h : topTargets) {
				remaining--;
				if (!isConnected() || _apiController == null)
					return;
				if (resubscribeOneTop(h) && remaining > 0)
					sleep(RESUB_PACING_MS);
			}
		}
		if (!optionTargets.isEmpty()) {
			info("Re-subscribe option top data opened before 2104 OK");
			for (OptionTopMktDataHandler h : optionTargets) {
				remaining--;
				if (!isConnected() || _apiController == null)
					return;
				if (resubscribeOneOptionTop(h) && remaining > 0)
					sleep(RESUB_PACING_MS);
			}
		}
	}

	////////////////////////////////////////////////////////////////
	// Account balance
	////////////////////////////////////////////////////////////////
	// Use AccountMVHandler instead, PositionHandler does not have CASH balance.
//	protected PositionHandler posHandler = new PositionHandler();
//	protected void subscribeAccountPosition() { // TODO Is this streaming updating?
//		_apiController.reqPositionsMulti("", "", posHandler);
//	}

	protected AccountMVHandler accountMVHandler = new AccountMVHandler();
	String focusAccount = "";
	private static final long ACCOUNT_MV_REFRESH_MS = 30000L;
	private final AtomicBoolean accountMvCycleRunning = new AtomicBoolean(false);

	public void subscribeAccountMV() {
		List<String> accounts = accList == null ? Collections.emptyList() : new ArrayList<>(accList);
		startAccountMvCycle(accounts);
	}

	public void reqAccountUpdates(JSONArray updateAcList) {
		List<String> accounts = new ArrayList<>();
		if (updateAcList != null) {
			for (Object account : updateAcList) {
				accounts.add((String) account);
			}
		}
		startAccountMvCycle(accounts);
	}

	private void startAccountMvCycle(List<String> accounts) {
		if (!accountMvCycleRunning.compareAndSet(false, true)) {
			log("Account MV cycle already running, skip");
			return;
		}
		new Thread(() -> {
			try {
				runAccountMvCycle(accounts);
			} finally {
				accountMvCycleRunning.set(false);
			}
		}, "GatewayControllerAccountMVCycle").start();
	}

	private void runAccountMvCycle(List<String> accounts) {
		rmAccountCycle.run(accounts, focusAccount, new RmAccountCycle.Updates() {
			@Override
			public void subscribe(boolean on, String account) {
				if (_apiController != null)
					_apiController.reqAccountUpdates(on, account, accountMVHandler);
			}
			@Override
			public boolean connected() {
				return isConnected() && _apiController != null;
			}
		}, rmAccountFeed, msg -> log(msg));
	}

	////////////////////////////////////////////////////////////////
	// Account Summary
	////////////////////////////////////////////////////////////////
	protected AccountSummaryHandler accountSummaryHandler = new AccountSummaryHandler();
	private boolean accountSummaryActive = false;
	private int lastAccountSummaryReqId = 0;

	protected int queryAccountSummary() {
		if (!isConnected() || _apiController == null) {
			return 0;
		}
		if (accountSummaryActive) {
			log("Account summary already subscribed, skip req " + lastAccountSummaryReqId);
			return lastAccountSummaryReqId;
		}
		cancelAccountSummarySub();
		if (!isConnected()) {
			return 0;
		}
		accountSummaryHandler.beginSnapshot();
		_apiController.reqAccountSummary("All", AccountSummaryTag.values(), accountSummaryHandler);
		lastAccountSummaryReqId = _apiController.lastReqId();
		accountSummaryActive = true;
		return lastAccountSummaryReqId;
	}

	private void cancelAccountSummarySub() {
		if (_apiController == null) {
			accountSummaryActive = false;
			return;
		}
		if (lastAccountSummaryReqId != 0)
			_apiController.cancelAccountSummaryByReqId(lastAccountSummaryReqId);
		_apiController.cancelAccountSummary(accountSummaryHandler);
		accountSummaryActive = false;
		lastAccountSummaryReqId = 0;
	}

	////////////////////////////////////////////////////////////////
	// Order & trades updates.
	////////////////////////////////////////////////////////////////
	protected AllOrderHandler orderCacheHandler = new AllOrderHandler(this);

	/** AllOrderHandler calls this once both order snapshots have ended. */
	public void requestExecutions() {
		if (_apiController == null) return;
		_apiController.reqExecutions(new ExecutionFilter(), orderCacheHandler);
	}

	protected void refreshLiveOrders() {
		_apiController.takeFutureTwsOrders(orderCacheHandler);
		_apiController.takeTwsOrders(orderCacheHandler);
		_apiController.reqLiveOrders(orderCacheHandler);
	}

	protected void refreshCompletedOrders() {
		_apiController.reqCompletedOrders(orderCacheHandler);
	}

	////////////////////////////////////////////////////////////////
	// Order actions
	////////////////////////////////////////////////////////////////
	protected int placeOrder(IBOrder order) throws Exception {
		if (order.omsClientOID() == null)
			throw new Exception("Abort placing order without OMS client_oid, no orderRef?");
		if ("ISLAND".equals(order.contract.exchange())) {
//			Upcoming ISLAND to NASDAQ naming change will make all of the ISLAND exchange definitions invalid.
//			As a compatibility measure a new setting has been introduced in TWS 10.16+: "Compatibility Mode: Send ISLAND for US Stocks trading on NASDAQ".
//			This setting will enable all of the contract definitions with ISLAND exchange to be still acknowledged.
//			It is strongly recommended to start implementing the NASDAQ exchange definition.
			order.contract.exchange("NASDAQ");
		}
		_apiController.placeOrModifyOrder(order.contract, order.order,
				new SingleOrderHandler(this, orderCacheHandler, order));
		if (order.toBePlaced && order.orderId() != 0)
			orderCacheHandler.registerSubmittedOrder(order);
		return _apiController.lastReqId();
	}

	protected int cancelOrder(String omsId) {
		boolean isPending = false;
		IBOrder order = orderCacheHandler.orderByOMSId(omsId);
		if (order == null) {
			order = orderCacheHandler.pendingOrderByOMSId(omsId);
			isPending = order != null;
		}
		if (order == null) {
			err("Abort order cancelling, no order by oms id " + omsId);
			return 0;
		} else if (order.orderId() == 0) {
			err("Abort order cancelling, invalid order id 0 by omsId " + omsId + " refreshing orders now");
			// Might because some order updates is not received.
			refreshLiveOrders();
			return 0;
		}
		log("Find order by oms id " + omsId + (isPending ? " (pending)" : "") + " cancel " + order.orderId() + "\n" + order.toString());

		// Pending orders already have SingleOrderHandler in ApiController.m_orderHandlers; pass null to avoid duplicate error callbacks.
		_apiController.cancelOrder(order.orderId(), isPending ? null : new SingleOrderHandler(this, orderCacheHandler, order));
		return _apiController.lastReqId();
	}

	protected int cancelAll() {
		_apiController.cancelAllOrders();
		return _apiController.lastReqId();
	}

	protected int editOrder(String omsId, JSONObject changeInfo) throws Exception {
		IBOrder ibOrder = orderCacheHandler.orderByOMSId(omsId);
		if (ibOrder == null) {
			err("Abort order editing, no order by oms id " + omsId);
			return 0;
		} else if (ibOrder.orderId() == 0) {
			err("Abort order editing, invalid order id 0 by omsId " + omsId + " refreshing orders now");
			// Might because some order updates is not received.
			refreshLiveOrders();
			return 0;
		} else if (!ibOrder.orderState.status().isActive()) {
			err("Abort order editing, order status is not active by omsId " + omsId + " refreshing orders now");
			return 0;
		}

		ibOrder.setParams(changeInfo);
		ibOrder.sanitizeForModify();
		placeOrder(ibOrder);

		return _apiController.lastReqId();
	}

	////////////////////////////////////////////////////////////////
	// Contract details query.
	////////////////////////////////////////////////////////////////
	public int queryContractListWithCache(JSONObject contractWithLimitInfo) {
		IBContract contract = new IBContract(contractWithLimitInfo);
		// Query this in cache, would trigger reqContractDetails() if cache missed.
		JSONObject details = ContractDetailsHandler.findDetails(contract);
		if (details != null) // Cache hit.
			return 0;
		return _apiController.lastReqId();
	}

	public int queryContractList(IBContract ibc) {
		_apiController.reqContractDetails(ibc, ContractDetailsHandler.instance);
		return _apiController.lastReqId();
	}

	public int queryMarketRule(int ruleId) {
		_apiController.reqMarketRule(ruleId, MarketRuleHandler.instance);
		return _apiController.lastReqId();
	}

	private boolean isQueryApiReady() {
		return isConnected() && _apiController != null && _apiController.isClientConnected();
	}

	private void failPendingQueries() {
		IBApiController ctrl = _apiController;
		if (ctrl != null) {
			ctrl.failAllPendingQueries();
		}
		contractQueryCoordinator.failAllInFlight();
		secDefOptParamsCoordinator.failAllInFlight();
	}

	public int queryContractListToRedis(JSONObject contractWithLimitInfo, Long id) throws Exception {
		return ContractDetailsHandler.executeContractListQuery(
				contractWithLimitInfo,
				id,
				isQueryApiReady(),
				contractQueryCoordinator,
				(ibc, cb) -> _apiController.reqTrackedContractDetails(ibc, cb),
				ContractDetailsHandler.instance::contractDetails);
	}

	public int querySecDefOptParamsToRedis(JSONObject cmdJson, Long id) throws Exception {
		return SecDefOptParamsHandler.executeQuery(
				cmdJson,
				id,
				isQueryApiReady(),
				secDefOptParamsCoordinator,
				(spec, cb) -> _apiController.reqSecDefOptParams(
						spec.underlyingSymbol, spec.futFopExchange,
						spec.underlyingSecType, spec.underlyingConId, cb));
	}

	////////////////////////////////////////////////////////////////
	// History data
	////////////////////////////////////////////////////////////////
	protected int queryHistoryDataToRedis(JSONObject j, Long id) throws Exception {
		String endDateTime = j.getString("endDateTime");
		Integer duration = j.getInteger("duration");
		if (endDateTime == null || endDateTime.length() == 0)
			throw new Exception("FIND_HISTORY missing endDateTime");
		if (duration == null || duration <= 0)
			throw new Exception("FIND_HISTORY missing or invalid duration");
		IBContract contract = new IBContract(j.getJSONObject("contract"));

		HistoricalDataHandler handler = new HistoricalDataHandler(id);
		BarSize barSize = BarSize._1_day;
		if (j.containsKey("barSize")) {
			try {
				barSize = BarSize.valueOf(j.getString("barSize"));
			} catch (Exception e) {
				err("Invalid bar size " + j.getString("barSize") + ", use default 1 day");
			}
		}
		WhatToShow whatToShow = WhatToShow.TRADES;
		if (j.containsKey("whatToShow")) {
			try {
				whatToShow = WhatToShow.valueOf(j.getString("whatToShow"));
			} catch (Exception e) {
				err("Invalid whatToShow " + j.getString("whatToShow") + ", use default TRADES");
			}
		}

		_apiController.reqHistoricalData(contract, endDateTime, duration, DurationUnit.DAY, barSize,
				whatToShow, false, false, handler);
		return _apiController.lastReqId();
	}

	////////////////////////////////////////////////////////////////
	// Redis control place/cancel order
	////////////////////////////////////////////////////////////////
//	private static Thread listenPlaceOrderQueueThread = new Thread();
//	private static Thread listenCancelOrderQueueThread = new Thread();
//	private final boolean TEST_REDIS_TRADE = false;
//	private List<String> placeOidCache = new ArrayList<>();
//
//	private void teardownListenOrder() {
//		if (listenPlaceOrderQueueThread.isAlive()) {
//			listenPlaceOrderQueueThread.interrupt();
//			err("Tear down listenPlaceOrderQueueThread");
//		}
//		if (listenCancelOrderQueueThread.isAlive()) {
//			listenCancelOrderQueueThread.interrupt();
//			err("Tear down listenCancelOrderQueueThread");
//		}
//	}
//
//	private void listenRedis() {
//		String placeOrderQueue = "test_place_order_queue";
//		String orderDataPool = "test_order_data_pool";
//		String placeOrderPassQueue = "test_place_order_pass_queue";
//
//		if (listenPlaceOrderQueueThread.isAlive()) {
//			listenPlaceOrderQueueThread.interrupt();
//		}
//		listenPlaceOrderQueueThread = new Thread(new Runnable() {
//			public void run() {
//				while (true) {
//					try {
//						if (Redis.connectivityTest() == false) {
//							sleep(1000);
//							continue;
//						}
//						Redis.exec(new Consumer<Jedis>() {
//							@Override
//							public void accept(Jedis r) {
////								log("place r.info(): " + r.info());
//								List<String> topDataList = r.brpop(60, placeOrderQueue);
//								if (topDataList == null || topDataList.size() == 0) {
//
//								} else {
//									String oid = topDataList.get(1);
//									IBOrder order = orderCacheHandler.orderByOMSId(oid);
//									if (order != null) {
//										err("orderId '" + oid + "' already exists");
//									} else {
//										String orderData = r.hget(orderDataPool, oid);
//										JSONObject j = null;
//										try {
//											j = JSON.parseObject(orderData);
//											JSONObject orderJson = j.getJSONObject("iborder");
//											IBOrder ibo = new IBOrder(orderJson);
//											Long orderTs = orderJson.getLongValue("timestamp");
//
//											if (System.currentTimeMillis() - 2000 > orderTs) {
//												log("test: order is oldest -> " + oid);
//												r.lpush(placeOrderPassQueue, oid);
//											} else {
//												placeOrder(ibo);
//												placeOidCache.add(oid);
//												log("test: place order -> " + oid);
//											}
//										} catch (Exception e) {
//											e.printStackTrace();
//											err("<<< CMD " + orderData);
//											err("Failed to parse command " + e.getMessage());
//										}
//									}
//								}
//							}
//						});
//					} catch (Exception e) {
//						err("Failed to listenPlaceOrderQueueThread " + e.getMessage());
//						return;
//					}
//
//				}
//			}
//		});
//		listenPlaceOrderQueueThread.start();
//
//		if (listenCancelOrderQueueThread.isAlive()) {
//			listenCancelOrderQueueThread.interrupt();
//		}
//		String cancelOrderQueue = "test_cancel_order_queue";
//		listenCancelOrderQueueThread = new Thread(new Runnable() {
//			public void run() {
//				while (true) {
//					try {
//						if (Redis.connectivityTest() == false) {
//							sleep(1000);
//							continue;
//						}
//						Redis.exec(new Consumer<Jedis>() {
//							@Override
//							public void accept(Jedis r) {
////								log("cancel r.info(): " + r.info());
//								List<String> topDataList = r.brpop(60, cancelOrderQueue);
//
//								if (topDataList == null || topDataList.size() == 0) {}
//								else {
//									String cancelId = topDataList.get(1);
//									//							Push back to the queue and delete again after successful cancellation
//									r.rpush(cancelOrderQueue, cancelId);
//
//									int apiReqId = cancelOrder(cancelId);
//									if (apiReqId == 0 && placeOidCache.contains(cancelId)) {
//										log("oid -> " + cancelId + " not submit to place order");
//									} else {
//										r.lrem(cancelOrderQueue, 60, cancelId);
//										log("test: call cancel -> " + cancelId + " apiReqId: " + apiReqId);
//									}
//								}
//							}
//						});
//					} catch (Exception e) {
//						err("Failed to listenCancelOrderQueueThread " + e.getMessage());
//						return;
//					}
//				}
//			}
//		});
//		listenCancelOrderQueueThread.start();
//	}
	////////////////////////////////////////////////////////////////
	// Life cycle and command processing
	////////////////////////////////////////////////////////////////

//	private  static Timer connectTimer = new Timer("GatewayControllerDelayTask _postConnected()");
	private static TimerTask connectTimerTask;
	private static int connectMark = 0;
	private int retryConnectCount = 0;
	private final Timer connectTimer = new Timer("GatewayControllerDelayTask _postConnected()", true);

	@Override
	protected void _postConnected() {
		log("_postConnected");
		// Reset every cache status.
		// Contract detail cache does not need to be reset, always not changed.
		orderCacheHandler.resetStatus();

		// Then subscribe market data.
		// if (_apiController == null) _connect();
		// restartMarketData();

		log("_postConnected delay 3 seconds to subscribe MV and refresh orders");

		if (connectTimerTask != null) {
			connectTimerTask.cancel();
			connectTimerTask = null;
		}
		connectMark = connectMark < 1000 ? connectMark + 1 : 0;
		connectTimerTask = new TimerTask() {
			@Override
			public void run() {
				final int cacheMark = connectMark;
				while (true) {
					// Make sure only one connectTimerTask
					if (cacheMark != connectMark) {
						break;
					}
					if (isConnected() && accList != null && _apiController != null) {
						cleanCacheSubPair();
						// reqExecutions waits for openOrderEnd and completedOrdersEnd.
						restartMarketData();
						subscribeAccountMV();
						queryAccountSummary();
						log("_postConnected : refresh alive and completed orders");
						refreshLiveOrders();
						refreshCompletedOrders();
//						if (TEST_REDIS_TRADE) listenRedis();
						connectTimerTask = null;
						retryConnectCount = 0;
						break;
					} else {
						log("_postConnected : isConnected " + isConnected() + " accList not null? " + (accList != null) + " retryConnectCount: " + retryConnectCount);
						cleanCacheSubPair();
						if (retryConnectCount >= 60) {
							log("retryConnectCount >= 60, call _connect");
							_connect();
							retryConnectCount = 0;
						} else {
							retryConnectCount++;
							sleep(1000);
						}
					}
				}
			}
		};

		// To have enough contract data to replace 'SMART' exchange
		// Delay to subscribe order snapshot
		connectTimer.schedule(connectTimerTask, 3000);
	}

//	protected void checkConnect() {
//		Redis.setex(name() + "_CONNECTION", 10, "Not None");
//		isConnected();
//	}

	@Override
	protected void _postDisconnected() {
		log("_postDisconnected");
		failPendingQueries();
		accountSummaryActive = false;
		orderCacheHandler.teardownOMS("_postDisconnected()");
		orderCacheHandler.resetStatus();
//		teardownListenOrder();
	}

	private JedisPubSub newCommandPubSub() {
		return new JedisPubSub() {
		public void onMessage(String channel, String message) {
			JSONObject j = null;
			try {
				j = JSON.parseObject(message);
			} catch (Exception e) {
				err("<<< CMD " + message);
				err("Failed to parse command " + e.getMessage());
				return;
			}
//			log("test: _twsConnected: "+ _twsConnected + ", _apiConnected: "+ _apiConnected);
			try {
				// if (!isConnected()) _connect();
			} catch (Exception e) {
				err("Failed to connect " + e.getMessage());
			}
			final Long id = j.getLong("id");
			info("<<< CMD " + id + " " + j.getString("cmd"));
			String errorMsg = null;
			String response = null; // Some commands could have response directly.
			int apiReqId = 0;
			log(j.getString("cmd"));
			try {
				switch (j.getString("cmd")) {
//				case "SUB_ODBK":
//					apiReqId = subscribeDepthData(new IBContract(j.getJSONObject("contract")));
//					break;
				case "SUB_ODBK_MARK":
					apiReqId = subscribeDepthDataAndMarkHost(new IBContract(j.getJSONObject("contract")), j.getString("botId"));
					break;
				case "UNSUB_ODBK":
					apiReqId = unsubscribeDepthData(new IBContract(j.getJSONObject("contract")));
					break;
				case "UNSUB_ODBK_MARK":
					apiReqId = unsubscribeDepthDataAndMarkHost(new IBContract(j.getJSONObject("contract")), j.getString("botId"));
					break;
//				case "SUB_TOP":
//					apiReqId = subscribeTopData(new IBContract(j.getJSONObject("contract")));
//					break;
				case "SUB_TOP_MARK":
					apiReqId = subscribeTopDataAndMarkHost(new IBContract(j.getJSONObject("contract")), j.getString("botId"));
					break;
				case "UNSUB_TOP":
					apiReqId = unsubscribeTopData(new IBContract(j.getJSONObject("contract")));
					break;
				case "UNSUB_TOP_MARK":
					apiReqId = unsubscribeTopDataAndMarkHost(new IBContract(j.getJSONObject("contract")), j.getString("botId"));
					break;
				// case "SNAPSHOT":
				// 	apiReqId = snapshotData(new IBContract(j.getJSONObject("contract")));
				// 	break;
				case "RESET":
					contractQueryCoordinator.clearCache();
					secDefOptParamsCoordinator.clearCache();
					_postConnected();
					break;
				case "FIND_CONTRACTS":
					apiReqId = queryContractListWithCache(j.getJSONObject("contract"));
					break;
				case "FIND_CONTRACTS_TO_REDIS":
					apiReqId = queryContractListToRedis(j.getJSONObject("contract"), id);
					break;
				case "FIND_SEC_DEF_OPT_PARAMS":
					apiReqId = querySecDefOptParamsToRedis(j, id);
					break;
				case "PLACE_ORDER":
					apiReqId = placeOrder(new IBOrder(j.getJSONObject("iborder")));
					break;
				case "CANCEL_ORDER":
					apiReqId = cancelOrder(j.getString("omsId"));
					break;
				case "CANCEL_ALL":
					apiReqId = cancelAll();
					break;
				case "EDIT_ORDER":
					apiReqId = editOrder(j.getString("omsId"), j.getJSONObject("changeInfo"));
					break;
				case "ACCOUNT_LIST":
					response = JSON.toJSONString(accList);
					break;
				case "UPDATE_ACCOUNT_MV":
					reqAccountUpdates(j.getJSONArray("updateAcList"));
					break;
				case "UPDATE_FOCUS_ACCOUNT":
					focusAccount = j.getString("focusAccount");
					if (focusAccount == null) focusAccount = "";
					if (!focusAccount.isEmpty())
						startAccountMvCycle(Collections.singletonList(focusAccount));
					break;
				case "FIND_ACCOUNT_SUMMARY":
					apiReqId = queryAccountSummary();
					break;
				case "FIND_HISTORY":
					apiReqId = queryHistoryDataToRedis(j, id);
					break;
				case "FIND_ORDER_PICK_CONTRACT":
					IBContract pickContract = new IBContract(j.getJSONObject("contract"));
					ContractDetailsHandler.findDetails(pickContract);
					response = JSON.toJSONString(pickContract.toJSON());
					break;
				case "REQ_EXECUTIONS":
					_apiController.reqExecutions(new ExecutionFilter(), new TradeReportHandler(orderCacheHandler::resolveExecutionOrderRef));
					break;
				case "LOG_CONNECTION":
					log("_apiConnected: " + _apiConnected + " _twsConnected: " + _twsConnected);
					break;
				case "TEST_DISCONNECT":
					log("isConnected: " + isConnected());
					disconnected();
					break;
				case "TEST_DISCONNECT_2":
					_twsConnected = false;
					_markDisconnected();
					break;
				case "REFRESH_TODAY_ORDERS":
					refreshLiveOrders();
					refreshCompletedOrders();
					break;
//				case "TEST_PNL":
//					_apiController.reqExecutions();
//				case "UPDATE_OPT_GREEKS":
//					info("Double.MAX_VALUE: " + Double.MAX_VALUE);
//					for (IBContract c : accountMVHandler.ibc_cache.values()) {
//						if (c.secType() != SecType.OPT) {
//							OptionTopMktDataHandler optHandler = new OptionTopMktDataHandler(c, false, false);
//							_apiController.reqOptionMktData(c, "", true , false, optHandler);
//						} else {
//							TopMktDataHandler handler = new TopMktDataHandler(c, false, false);
//							_apiController.reqTopMktData(c, "", true , false, handler);
//						}
////						break;
//					}
				default:
					errorMsg = "Unknown cmd " + j.getString("cmd");
					err(errorMsg);
					break;
				}
			} catch (Exception e) {
				errorMsg = e.getMessage();
				e.printStackTrace();
			} finally { // Reply with id in boradcasting.
				info(">>> ACK " + id + " ibApiId " + apiReqId);
				JSONObject r = new JSONObject();
				r.put("type", "ack");
				r.put("reqId", id);
				r.put("ibApiId", apiReqId);
				if (errorMsg != null)
					r.put("err", errorMsg);
				if (response != null)
					r.put("res", response);
				Redis.pub(ackChannel, r);
			}
		}
		};
	}

	private void listenCommand() throws Exception {
		while (true) {
			Redis.exec(new Consumer<Jedis>() {
				@Override
				public void accept(Jedis t) {
					String cmdChannel = "IBGateway:" + _name + ":CMD";
					info("Command listening started at " + cmdChannel);
					t.subscribe(newCommandPubSub(), cmdChannel);
				}
			});
			err("Restart command listening in 1 second");
			sleep(1000);
		}
	}

	////////////////////////////////////////////////////////////////
	// TWS Message processing
	////////////////////////////////////////////////////////////////
	@Override
	public void message(int id, long errorTime, int errorCode, String errorMsg, String advancedOrderRejectJson) {
		log("id:" + id + ", code:" + errorCode + ", msg:" + errorMsg + ", advancedOrderRejectJson:"
				+ advancedOrderRejectJson);
		JSONObject j = new JSONObject();
		j.put("type", "msg");
		j.put("ibApiId", id);
		j.put("code", errorCode);
		j.put("msg", errorMsg);
		switch (errorCode) {
		case 200: // No security/exchange has been found for the request
			Redis.pub(ackChannel, j);
			break;
		case 309: // Max number (3) of market depth requests has been reached
			String depthJobKey = _depthTaskByReqID.remove(id);
			if (depthJobKey != null) {
				err("Remove failed depth task " + depthJobKey);
				_depthTasks.remove(depthJobKey);
				j.put("type", "error");
				j.put("msg", "depth req failed " + depthJobKey);
				j.put("detail", depthJobKey + " " + errorMsg);
				Redis.pub(ackChannel, j);
				break;
			}
			Redis.pub(ackChannel, j);
			break;
		case 317: // Market depth data has been RESET. Please empty deep book contents before
					// applying any new entries.
			log("Market depth reset, re-subscribe depth data only.");
			resubscribeDepthOnly();
			break;
		case 1102: // Connectivity between IB and TWS has been restored- data maintained.
			super.message(id, errorTime, errorCode, errorMsg, advancedOrderRejectJson);
			synchronized (mktDataSubLock) {
				ensureDelayedMarketDataType(true);
			}
			break;
		case 2103: // Market data farm connection is broken
			super.message(id, errorTime, errorCode, errorMsg, advancedOrderRejectJson);
			break;
		case 2104: // Market data farm connection is OK
			super.message(id, errorTime, errorCode, errorMsg, advancedOrderRejectJson);
			schedule2104Resubscribe(errorMsg, System.currentTimeMillis());
			break;
		case 2105: // HMDS data farm connection is broken
			super.message(id, errorTime, errorCode, errorMsg, advancedOrderRejectJson);
			break;
		case 2108: // Market data farm connection is inactive but should be available upon demand
			super.message(id, errorTime, errorCode, errorMsg, advancedOrderRejectJson);
			break;
		case 2157: // msg:Sec-def data farm connection is broken:secdefhk
			break;
		case 10089:
			// Requested market data requires additional subscription for API.
			handleSubscribeError(id);
			break;
		case 354:
			// Requested market data is not subscribed.
			// Check API status by selecting the Account menu then under Management choose Market Data Subscription Manager and/or availability of delayed data.
			handleSubscribeError(id);
			break;
		case 162:
			j.put("type", "error");
			j.put("msg", errorMsg);
			Redis.pub(ackChannel, j);
			warn("Unhandled Message: id:" + id + ", code:" + errorCode + ", msg:" + errorMsg);
			break;
		case 322:
			if (errorMsg != null && errorMsg.toLowerCase().contains("account summary")) {
				warn("Account summary already subscribed, cancel then skip: id:" + id + " " + errorMsg);
				cancelAccountSummarySub();
				break;
			}
			super.message(id, errorTime, errorCode, errorMsg, advancedOrderRejectJson);
			if (super.latestMsgIsOkay == false)
				Redis.pub(ackChannel, j);
			break;
		default:
			super.message(id, errorTime, errorCode, errorMsg, advancedOrderRejectJson);
			if (super.latestMsgIsOkay == false)
				Redis.pub(ackChannel, j);
			break;
		}
	}

	public void ack(JSONObject j) {
		Redis.pub(ackChannel, j);
	}
}
