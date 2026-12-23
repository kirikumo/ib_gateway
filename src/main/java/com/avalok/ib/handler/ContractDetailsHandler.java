package com.avalok.ib.handler;

import static com.bitex.util.DebugUtil.*;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.avalok.ib.GatewayController;
import com.avalok.ib.IBContract;
import com.avalok.ib.controller.IBApiController;
import com.bitex.util.Redis;
import com.ib.client.*;
import com.ib.client.Types.SecType;
import com.ib.controller.ApiController.*;

// Write STK and FUT info to redis:
// IBGateway:Contract:FUT:CMECRYPTO:USD-BRR:20210625:5
// IBGateway:Contract:FUT:CMECRYPTO:USD-BRR:20210625:0.1
// IBGateway:Contract:STK:SEHK:HKD-1137
public class ContractDetailsHandler implements IContractDetailsHandler {
	////////////////////////////////////////////////////////////////
	// Fill IBContract details, query if possible.
	////////////////////////////////////////////////////////////////
	public static final Map<String, IBContract> KNOWN_CONTRACTS = new ConcurrentHashMap<>();
	public static final Map<String, JSONObject> KNOWN_CONTRACT_DETAILS = new ConcurrentHashMap<>();
	public static GatewayController GW_CONTROLLER = null;
	public static final Map<String, Long> QUERY_HIS = new ConcurrentHashMap<>();
	/** Skip IB re-query while a successful detail is younger than this. Longer than the 30s account cycle. */
	static final long KNOWN_CONTRACT_REFRESH_MS = 24L * 60 * 60 * 1000;
	public static final ContractDetailsHandler instance = new ContractDetailsHandler();
	private ContractDetailsHandler() {}

	public interface RmDetailsListener {
		void onContract(Contract contract);
	}
	private static volatile RmDetailsListener rmDetailsListener;
	public static void setRmDetailsListener(RmDetailsListener listener) {
		rmDetailsListener = listener;
	}

	/**
	 * Known exchange for a portfolio contract that arrived without one.
	 * Same conid only. Skips SMART so the balance key stays off the router.
	 */
	public static String knownExchange(int conid) {
		if (conid == 0) return null;
		String fromPrimary = null;
		for (IBContract known : KNOWN_CONTRACTS.values()) {
			if (known == null || known.conid() != conid) continue;
			String exch = usableExchange(known.exchange());
			if (exch != null) return exch;
			if (fromPrimary == null) fromPrimary = usableExchange(known.primaryExch());
		}
		return fromPrimary;
	}

	/** Non-empty and not SMART. */
	private static String usableExchange(String v) {
		if (v == null) return null;
		String t = v.trim();
		if (t.isEmpty() || "SMART".equals(t)) return null;
		return t;
	}

	public static boolean fillIBContract(IBContract ibc) {
		Collection<IBContract> contracts = KNOWN_CONTRACTS.values();
		IBContract result = null;
		for (IBContract _ibc : contracts) {
			// Don't fill with those SMART exchange contract
//			if (_ibc.exchange().equals("SMART") == false && ibc.matchFullDetails(_ibc)) {
			if (ibc.matchFullDetails(_ibc)) {
				if (result == null)
					result = _ibc;
				else if (ibc.shownName() == null)
					warn("Multiple results matches:" + ibc.shownName());
				else
					warn("Multiple results matches:" + ibc.toJSON());
			}
		}
		if (result != null) {
			log("fillIBContract: "+ result);
			ibc.copyFrom(result);
			return true;
		}
		log("No fillIBContract");
		return false;
	}

	public static JSONObject findDetails(IBContract ibc) {
		if (GW_CONTROLLER != null) queryDetails(ibc);

		if (ibc.isFullDetailed() == false)
			fillIBContract(ibc);
		String key = ibc.shownName();
		if (key == null) key = ibc.toString();
		JSONObject ret = KNOWN_CONTRACT_DETAILS.get(key);
		if (ret != null) return ret;
		return null;
	}

	// public static boolean fillSmartIBContract(IBContract ibc, int aggGroup) {
	// 	// Aggregated group Indicates the smart-routing group to which a contract belongs.
	// 	// contracts which cannot be smart-routed have aggGroup = -1.
	// 	if (aggGroup == -1) return fillIBContract(ibc);

	// 	Collection<IBContract> contracts = KNOWN_CONTRACTS.values();
	// 	IBContract result = null;
	// 	for (IBContract _ibc : contracts) {
	// 		Integer _knowAggGroup = (int) KNOWN_CONTRACT_DETAILS.get(_ibc.shownName()).get("aggGroup");
	// 		// Don't fill with those SMART exchange contract
	// 		if ( _knowAggGroup == aggGroup && _ibc.exchange().equals("SMART") == false && ibc.matchFullDetails(_ibc)) {
	// 			if (result == null)
	// 				result = _ibc;
	// 			else if (ibc.shownName() == null)
	// 				warn("Multiple results matches:" + ibc.shownName());
	// 			else
	// 				warn("Multiple results matches:" + ibc);

	// 			if (result.exchange().equals("NYSE")) break;
	// 		}
	// 	}
	// 	if (result != null) {
	// 		ibc.copyFrom(result);
	// 		return true;
	// 	}
	// 	return false;
	// }

	static boolean cachedFresh(String key, long now) {
		JSONObject known = KNOWN_CONTRACT_DETAILS.get(key);
		if (known == null) return false;
		Long ts = known.getLong("_timestamp");
		if (ts == null) return false;
		return now < ts + KNOWN_CONTRACT_REFRESH_MS;
	}

	protected static void queryDetails(IBContract ibc) {
		String key = ibc.shownName();
		if (key == null) key = ibc.toString();
		if (cachedFresh(key, System.currentTimeMillis())) return;
		Long lastQueryT = QUERY_HIS.get(key);

		if (lastQueryT == null || lastQueryT + 10_000 < System.currentTimeMillis()) {
			QUERY_HIS.put(key, System.currentTimeMillis());
			warn("--> Auto query contract details:" + key);
			if (ibc.isCombo()) {
				for (ComboLeg leg: ibc.comboLegs()) {
					JSONObject j = new JSONObject();
					j.put("conid", leg.conid());
					IBContract comboIbc = new IBContract(j);
					GW_CONTROLLER.queryContractList(comboIbc);
				}
			}
			else {
				GW_CONTROLLER.queryContractList(ibc);
				if (ibc.exchange() != null && ibc.exchange().equals("SMART")) {
					IBContract ibc2 = new IBContract(ibc);
					ibc2.exchange(null);
					warn("--> Auto query contract details:" + key.replace("SMART", "???"));
					GW_CONTROLLER.queryContractList(ibc2);
				}
			}
		}
	}

	////////////////////////////////////////////////////////////////
	// Handler interfaces
	////////////////////////////////////////////////////////////////
	public void contractDetails(List<ContractDetails> list) {
		for (ContractDetails detail: list) {
			// info("<-- " + detail);
			Contract c = detail.contract();
			IBContract ibc = new IBContract(c);
			String shortName = new IBContract(c).shownName();
			String marketRuleIds = detail.marketRuleIds();
			log("<-- contract detail " + shortName + " , mkt rule list " + marketRuleIds);
			if (marketRuleIds != null) {
				for (String id : marketRuleIds.split(",")) {
					int i = -1;
					try {
						i = Integer.parseInt(id);
					} catch (Exception e) {
						err("Unexpected market rule id " + id);
						continue;
					}
					MarketRuleHandler.getMarketRule(i);
				}
			}
			JSONObject json = writeDetail("IBGateway:Contract:"+shortName, detail);
			KNOWN_CONTRACTS.put(shortName, ibc);
			KNOWN_CONTRACT_DETAILS.put(shortName, json);
			RmDetailsListener listener = rmDetailsListener;
			if (listener != null && c != null) listener.onContract(c);
//			if (ibc.exchange().equals( "SMART")) {
//				String fixShortName = shortName.replace("SMART", ibc.primaryExch());
//				log("Fix shortName: " + shortName + " -> " + fixShortName);
//				JSONObject json2 = writeDetail("IBGateway:Contract:" + fixShortName, detail);
//				KNOWN_CONTRACTS.put(fixShortName, ibc);
//				KNOWN_CONTRACT_DETAILS.put(fixShortName, json2);
//			}
		}
	}

	private JSONObject writeDetail(String key, ContractDetails detail) {
		JSONObject j = new JSONObject();
		// vim marco helps a lot from ContractDetails source code.
		j.put("contract", new IBContract(detail.contract()).toJSON());
		j.put("marketName", detail.marketName());
		j.put("minTick", detail.minTick());
		j.put("priceMagnifier", detail.priceMagnifier());
		j.put("orderTypes", detail.orderTypes());
		j.put("validExchanges", detail.validExchanges());
		j.put("underConId", detail.underConid());
		j.put("longName", detail.longName());
		j.put("contractMonth", detail.contractMonth());
		j.put("industry", detail.industry());
		j.put("category", detail.category());
		j.put("subcategory", detail.subcategory());
		j.put("timeZoneId", detail.timeZoneId());
		j.put("tradingHours", detail.tradingHours());
		j.put("liquidHours", detail.liquidHours());
		j.put("evRule", detail.evRule());
		j.put("evMultiplier", detail.evMultiplier());
//		j.put("mdSizeMultiplier", detail.mdSizeMultiplier());
		j.put("aggGroup", detail.aggGroup());
		j.put("underSymbol", detail.underSymbol());
		j.put("underSecType", detail.underSecType());
		j.put("marketRuleIds", detail.marketRuleIds());
		j.put("realExpirationDate", detail.realExpirationDate());
		j.put("lastTradeTime", detail.lastTradeTime());
		j.put("cusip", detail.cusip());
		j.put("ratings", detail.ratings());
		j.put("descAppend", detail.descAppend());
		j.put("bondType", detail.bondType());
		j.put("couponType", detail.couponType());
		j.put("callable", detail.callable());
		j.put("putable", detail.putable());
		j.put("coupon", detail.coupon());
		j.put("convertible", detail.convertible());
		j.put("maturity", detail.maturity());
		j.put("issueDate", detail.issueDate());
		j.put("nextOptionDate", detail.nextOptionDate());
		j.put("nextOptionType", detail.nextOptionType());
		j.put("nextOptionPartial", detail.nextOptionPartial());
		j.put("notes", detail.notes());
		j.put("minSize", jsonSize(detail.minSize()));
		j.put("sizeIncrement", jsonSize(detail.sizeIncrement()));
		j.put("suggestedSizeIncrement", jsonSize(detail.suggestedSizeIncrement()));
		j.put("_timestamp", System.currentTimeMillis()); // Write generated timestamp to redis
		
//		if (detail.contract().secType() == SecType.OPT) {
//			OptionTopMktDataHandler handler = (OptionTopMktDataHandler) GW_CONTROLLER.findMktDataHandler(new IBContract(detail.contract()));
//			if (handler != null) log("opt lastPrice: " + handler.lastTickPrice);
//			else log(handler);
//		} else {
//			TopMktDataHandler handler = (TopMktDataHandler) GW_CONTROLLER.findMktDataHandler(new IBContract(detail.contract()));
//			if (handler != null) log("top lastPrice: " + handler.lastTickPrice);
//			else log(handler);
//		}
//		j.put("lastPrice", "");

		log(">>> Redis " + key);
		Redis.setex(key, 2764800, j);
		return j;
	}

	// direct copy writeDetail
	JSONObject detailToJSONObject(ContractDetails detail) {
		JSONObject j = new JSONObject();
		// vim marco helps a lot from ContractDetails source code.
		j.put("contract", new IBContract(detail.contract()).toJSON());
		j.put("marketName", detail.marketName());
		j.put("minTick", detail.minTick());
		j.put("priceMagnifier", detail.priceMagnifier());
		j.put("orderTypes", detail.orderTypes());
		j.put("validExchanges", detail.validExchanges());
		j.put("underConId", detail.underConid());
		j.put("longName", detail.longName());
		j.put("contractMonth", detail.contractMonth());
		j.put("industry", detail.industry());
		j.put("category", detail.category());
		j.put("subcategory", detail.subcategory());
		j.put("timeZoneId", detail.timeZoneId());
		j.put("tradingHours", detail.tradingHours());
		j.put("liquidHours", detail.liquidHours());
		j.put("evRule", detail.evRule());
		j.put("evMultiplier", detail.evMultiplier());
//		j.put("mdSizeMultiplier", detail.mdSizeMultiplier());
		j.put("aggGroup", detail.aggGroup());
		j.put("underSymbol", detail.underSymbol());
		j.put("underSecType", detail.underSecType());
		j.put("marketRuleIds", detail.marketRuleIds());
		j.put("realExpirationDate", detail.realExpirationDate());
		j.put("lastTradeTime", detail.lastTradeTime());
		j.put("cusip", detail.cusip());
		j.put("ratings", detail.ratings());
		j.put("descAppend", detail.descAppend());
		j.put("bondType", detail.bondType());
		j.put("couponType", detail.couponType());
		j.put("callable", detail.callable());
		j.put("putable", detail.putable());
		j.put("coupon", detail.coupon());
		j.put("convertible", detail.convertible());
		j.put("maturity", detail.maturity());
		j.put("issueDate", detail.issueDate());
		j.put("nextOptionDate", detail.nextOptionDate());
		j.put("nextOptionType", detail.nextOptionType());
		j.put("nextOptionPartial", detail.nextOptionPartial());
		j.put("notes", detail.notes());
		j.put("minSize", jsonSize(detail.minSize()));
		j.put("sizeIncrement", jsonSize(detail.sizeIncrement()));
		j.put("suggestedSizeIncrement", jsonSize(detail.suggestedSizeIncrement()));
		j.put("_timestamp", System.currentTimeMillis()); // Write generated timestamp to redis

//		if (detail.contract().secType() == SecType.OPT) {
//			OptionTopMktDataHandler handler = (OptionTopMktDataHandler) GW_CONTROLLER.findMktDataHandler(new IBContract(detail.contract()));
//			if (handler != null) log("opt lastPrice: " + handler.lastTickPrice);
//		} else {
//			TopMktDataHandler handler = (TopMktDataHandler) GW_CONTROLLER.findMktDataHandler(new IBContract(detail.contract()));
//			if (handler != null) log("top lastPrice: " + handler.lastTickPrice);
//		}
//		j.put("lastPrice", "");
		return j;
	}

	public interface ContractDetailsDispatcher {
		int request(IBContract contract, IBApiController.TrackedContractDetailsCallback callback);
	}

	public static String contractQueryKey(IBContract ibc) {
		return String.join("|",
				String.valueOf(ibc.conid()),
				normKeyPart(ibc.symbol()),
				ibc.secType() == null ? "" : ibc.secType().name(),
				normKeyPart(ibc.lastTradeDateOrContractMonth()),
				normStrikeKeyPart(ibc.strike()),
				ibc.right() == null ? "" : ibc.right().name(),
				normKeyPart(ibc.multiplier()),
				normKeyPart(ibc.exchange()),
				normKeyPart(ibc.primaryExch()),
				normKeyPart(ibc.currency()),
				normKeyPart(ibc.localSymbol()),
				normKeyPart(ibc.tradingClass()));
	}

	private static String normKeyPart(String s) {
		return s == null ? "" : s.trim();
	}

	private static String normStrikeKeyPart(double strike) {
		if (strike == 0 || strike == Double.MAX_VALUE || Double.isNaN(strike) || Double.isInfinite(strike)) {
			return "";
		}
		return BigDecimal.valueOf(strike).stripTrailingZeros().toPlainString();
	}

	public static int executeContractListQuery(JSONObject contractWithLimitInfo, long reqId, boolean connected,
			RedisQueryCoordinator coordinator, ContractDetailsDispatcher dispatcher,
			Consumer<List<ContractDetails>> onFreshDetails) throws Exception {
		IBContract ibc;
		try {
			if (contractWithLimitInfo == null) {
				throw new IllegalArgumentException("FIND_CONTRACTS_TO_REDIS missing contract");
			}
			ibc = new IBContract(contractWithLimitInfo);
		} catch (Exception e) {
			coordinator.writeEmpty(reqId);
			throw e;
		}
		if (!connected) {
			coordinator.writeEmpty(reqId);
			throw new IllegalStateException("IB gateway is not connected");
		}
		String queryKey = contractQueryKey(ibc);
		return coordinator.submit(queryKey, reqId, completion -> {
			int apiReqId = dispatcher.request(ibc, (list, success) -> {
				boolean cacheable = success && list != null && !list.isEmpty();
				String payload = success
						? instance.detailListToJsonString(list)
						: RedisQueryCoordinator.EMPTY_ARRAY_JSON;
				completion.complete(payload, cacheable);
				if (cacheable && onFreshDetails != null) {
					onFreshDetails.accept(list);
				}
			});
			if (apiReqId < 0) {
				throw new IllegalStateException("IB gateway is not connected");
			}
			return apiReqId;
		});
	}

	public String detailListToJsonString(List<ContractDetails> list) {
		JSONArray array = new JSONArray();
		if (list != null) {
			for (ContractDetails detail : list) {
				array.add(detailToJSONObject(detail));
			}
		}
		return JSON.toJSONString(array);
	}

	public static void writeDetailListJson(long id, String jsonArray) {
		String key = "IBGateway:ReqIdContract:" + id;
		log("Redis -> " + key);
		Redis.setex(key, 300, jsonArray);
	}

	public void setexDetailList(List<ContractDetails> list, Long id) {
		writeDetailListJson(id, detailListToJsonString(list));
	}

	/** Raw IB size. Null when missing or invalid, so longValue does not turn a fraction into 0. */
	static Object jsonSize(Decimal d) {
		if (!Decimal.isValid(d))
			return null;
		return d.value().stripTrailingZeros();
	}

	public static void retainNeededContracts(Set<String> neededShownNameSet) {
		KNOWN_CONTRACTS.keySet().retainAll(neededShownNameSet);
		KNOWN_CONTRACT_DETAILS.keySet().retainAll(neededShownNameSet);
	}
}
