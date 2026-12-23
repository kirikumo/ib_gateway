package com.avalok.ib.controller;

import static com.bitex.util.DebugUtil.*;

import java.lang.reflect.Field;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;

import com.avalok.ib.IBContract;
import com.avalok.ib.handler.ContractDetailsHandler;
import com.ib.client.*;
import com.ib.client.Types.BarSize;
import com.ib.client.Types.DurationUnit;
import com.ib.client.Types.WhatToShow;
import com.ib.controller.*;
import com.ib.controller.ApiConnection.*;
import com.ib.controller.ApiController.IAccountHandler;
import com.ib.controller.ApiController.IAccountUpdateMultiHandler;
import com.ib.controller.ApiController.IPositionMultiHandler;
import com.ib.controller.ApiController.ICompletedOrdersHandler;
import com.ib.controller.ApiController.IConnectionHandler;
import com.ib.controller.ApiController.IContractDetailsHandler;
import com.ib.controller.ApiController.IDeepMktDataHandler;
import com.ib.controller.ApiController.IHistoricalDataHandler;
import com.ib.controller.ApiController.ILiveOrderHandler;
import com.ib.controller.ApiController.IMarketRuleHandler;
import com.ib.controller.ApiController.IOptHandler;
import com.ib.controller.ApiController.IOrderHandler;
import com.ib.controller.ApiController.IPositionHandler;
import com.ib.controller.ApiController.IRealTimeBarHandler;
import com.ib.controller.ApiController.ITopMktDataHandler;
import com.ib.controller.ApiController.ITradeReportHandler;
import com.ib.controller.ApiController.IOrderCancelHandler;
import com.ib.client.OrderCancel;

/**
 * A warpper of ApiController for rate control and other proxy.
 */
public class IBApiController {
	public interface TrackedContractDetailsCallback {
		void onComplete(List<ContractDetails> list, boolean success);
	}

	public interface TrackedSecDefOptParamsCallback {
		void onParam(String exchange, int underlyingConId, String tradingClass,
				String multiplier, Set<String> expirations, Set<Double> strikes);
		void onEnd(boolean success);
	}

	private ResilientApiController _api;
	public IBApiController(IConnectionHandler handler, ILogger inLogger, ILogger outLogger) {
		_api = new ResilientApiController(handler, inLogger, outLogger);
	}

	public boolean isClientConnected() {
		return _api.isClientConnected();
	}

	public void failAllPendingQueries() {
		_api.failAllPendingQueries();
	}

	/** The connect thread builds a new controller. The listener is static so non-enum statuses are still delivered. */
	public static void setRawOrderStatusListener(RawOrderStatusListener listener) {
		ResilientApiController.rawOrderStatusListener = listener;
	}
	private static final Field REQ_ID_FIELD;
	private static final Field CLIENT_FIELD;
	static {
		try {
			REQ_ID_FIELD = ApiController.class.getDeclaredField("m_reqId");
			REQ_ID_FIELD.setAccessible(true);
			CLIENT_FIELD = ApiController.class.getDeclaredField("m_client");
			CLIENT_FIELD.setAccessible(true);
		} catch (Exception e) {
			throw new ExceptionInInitializerError(e);
		}
	}
	private int reqId() {
		try {
			return REQ_ID_FIELD.getInt(_api);
		} catch (Exception e) {
			throw new IllegalStateException("ApiController.m_reqId", e);
		}
	}
	public int lastReqId() { return reqId() - 1; }
	public int nextReqId() { return reqId(); }

	////////////////////////////////////////////////////////////////
	// API Operation history.
	////////////////////////////////////////////////////////////////
	protected final ConcurrentLinkedQueue<String> _opRecs = new ConcurrentLinkedQueue<>();
	protected static final int OPERATION_HISTORY_MAX = 5;

	protected void recordOperationHistory(String his) {
		info("--> [" + nextReqId() + "] " + his);
		_opRecs.add(his);
		if (_opRecs.size() > OPERATION_HISTORY_MAX)
			_opRecs.poll();
	}

	public String[] lastOperationHistory() {
		String[] ret = new String[OPERATION_HISTORY_MAX];
		return _opRecs.toArray(ret);
	}

	////////////////////////////////////////////////////////////////
	// TWS API Rate controller
	////////////////////////////////////////////////////////////////
	protected static final int MAX_IB_API_RATE = 48; // TODO Where is limitation explanation?
	protected final ConcurrentLinkedQueue<Long> _apiRecs = new ConcurrentLinkedQueue<>();

	protected void twsAPIRateControl() {
		// NOTE: In BaseIbController, newController.connect uses '+PACEAPI' connection option to let TWS pace API calls by itself, so we can skip manual control here.
		//
		// synchronized(_apiRecs) {
		// 	if (_apiRecs.size() >= MAX_IB_API_RATE) {
		// 		long oldestTime = _apiRecs.poll();
		// 		while (_apiRecs.size() >= MAX_IB_API_RATE)
		// 			_apiRecs.poll();
		// 		// Wait until 1s after the oldestTime
		// 		long waitTime = 1000 - (System.currentTimeMillis() - oldestTime);
		// 		if (waitTime > 0) {
		// 			log("TWS api rate reached: " + MAX_IB_API_RATE + "/s, halt for " + waitTime + "ms");
		// 			sleep(waitTime);
		// 		}
		// 	}
		// 	_apiRecs.add(System.currentTimeMillis());
		// }
	}

	////////////////////////////////////////////////////////////////
	// Overwrite original API methods.
	////////////////////////////////////////////////////////////////
	public void connect( String host, int port, int clientId, String connectionOpts ) {
		recordOperationHistory("connect");
		_api.connect(host, port, clientId, connectionOpts);
	}
	public void disconnect() {
		recordOperationHistory("disconnect");
		_api.disconnect();
	}
	public void reqMarketRule(int marketRuleId, IMarketRuleHandler handler) {
		twsAPIRateControl();
		recordOperationHistory("marketRule:" + marketRuleId);
		_api.reqMarketRule(marketRuleId, handler);
	}
	public void reqAccountUpdates(boolean subscribe, String acctCode, IAccountHandler handler) {
		twsAPIRateControl();
		recordOperationHistory("reqAccountUpdates:" + acctCode);
		_api.reqAccountUpdates(subscribe, acctCode, handler);
	}
	public void reqAccountUpdatesMulti(String account, String modelCode, boolean ledgerAndNLV, IAccountUpdateMultiHandler handler) {
		twsAPIRateControl();
		recordOperationHistory("reqAccountUpdatesMulti:" + account);
		_api.reqAccountUpdatesMulti(account, modelCode, ledgerAndNLV, handler);
	}
	public void cancelAccountUpdatesMulti(IAccountUpdateMultiHandler handler) {
		twsAPIRateControl();
		recordOperationHistory("cancelAccountUpdatesMulti");
		_api.cancelAccountUpdatesMulti(handler);
	}
	public void reqPositionsMulti(String account, String modelCode, IPositionMultiHandler handler) {
		twsAPIRateControl();
		recordOperationHistory("reqPositionsMulti:" + account);
		_api.reqPositionsMulti(account, modelCode, handler);
	}
	public void cancelPositionsMulti(IPositionMultiHandler handler) {
		twsAPIRateControl();
		recordOperationHistory("cancelPositionsMulti");
		_api.cancelPositionsMulti(handler);
	}

	public void reqPositions(IPositionHandler handler) {
		twsAPIRateControl();
		recordOperationHistory("reqPositions");
		_api.reqPositions(handler);
	}
	public void cancelPositions(IPositionHandler handler) {
		twsAPIRateControl();
		recordOperationHistory("cancelPositions");
		_api.cancelPositions(handler);
	}
	public void reqDeepMktData(IBContract contract, int numRows, boolean isSmartDepth, IDeepMktDataHandler handler) {
		twsAPIRateControl();
		recordOperationHistory("reqDeepMktData:" + contract.shownName());
		_api.reqDeepMktData(contract, numRows, isSmartDepth, handler);
	}
	public void cancelDeepMktData(boolean isSmartDepth, IDeepMktDataHandler handler) {
		twsAPIRateControl();
		recordOperationHistory("cancelDeepMktData");
		_api.cancelDeepMktData(isSmartDepth, handler);
	}
    public void reqTopMktData(Contract contract, String genericTickList, boolean snapshot, boolean regulatorySnapshot, ITopMktDataHandler handler) {
		twsAPIRateControl();
		recordOperationHistory("reqTopMktData");
		_api.reqTopMktData(contract, genericTickList, snapshot, regulatorySnapshot, handler);
    }
    public void reqOptionMktData(Contract contract, String genericTickList, boolean snapshot, boolean regulatorySnapshot, IOptHandler handler) {
		twsAPIRateControl();
		recordOperationHistory("reqOptionMktData");
		_api.reqOptionMktData(contract, genericTickList, snapshot, regulatorySnapshot, handler);
    }
    public void cancelTopMktData( ITopMktDataHandler handler) {
		twsAPIRateControl();
		recordOperationHistory("cancelTopMktData");
		_api.cancelTopMktData(handler);
    }
	public void cancelOptionTopMktData( IOptHandler handler) {
		twsAPIRateControl();
		recordOperationHistory("cancelOptionTopMktData");
		_api.cancelOptionMktData(handler);
	}
	public void reqExecutions(ExecutionFilter filter, ITradeReportHandler handler) {
		twsAPIRateControl();
		recordOperationHistory("reqExecutions");
		_api.reqExecutions(filter, handler);
	}
	public void reqLiveOrders(ILiveOrderHandler handler) {
		twsAPIRateControl();
		recordOperationHistory("reqLiveOrders");
		_api.reqLiveOrders(handler);
	}
	public void takeTwsOrders(ILiveOrderHandler handler) {
		twsAPIRateControl();
		recordOperationHistory("takeTwsOrders");
		_api.takeTwsOrders(handler);
	}
	public void takeFutureTwsOrders(ILiveOrderHandler handler) {
		twsAPIRateControl();
		recordOperationHistory("takeFutureTwsOrders");
		_api.takeFutureTwsOrders(handler);
	}
	public void removeLiveOrderHandler(ILiveOrderHandler handler) {
		twsAPIRateControl();
		recordOperationHistory("removeLiveOrderHandler");
		_api.removeLiveOrderHandler(handler);
	}
	public void reqHistoricalData(Contract contract, String endDateTime, int duration, Types.DurationUnit durationUnit, Types.BarSize barSize, Types.WhatToShow whatToShow, boolean rthOnly, boolean keepUpToDate, IHistoricalDataHandler handler) {
		twsAPIRateControl();
		recordOperationHistory("reqHistoricalData");
		_api.reqHistoricalData(contract, endDateTime, duration, durationUnit, barSize, whatToShow, rthOnly, keepUpToDate, handler);
	}
	public void cancelHistoricalData(IHistoricalDataHandler handler) {
		twsAPIRateControl();
		recordOperationHistory("cancelHistoricalData");
		_api.cancelHistoricalData(handler);
	}
//	public void reqRealTimeBars(NewContract contract, WhatToShow whatToShow, boolean rthOnly, IRealTimeBarHandler handler) {
//		twsAPIRateControl();
//		recordOperationHistory("reqRealTimeBars:" + JSON.toJSONString(contract));
//		_api.reqRealTimeBars(contract, whatToShow, rthOnly, handler);
//	}
	public void cancelRealtimeBars(IRealTimeBarHandler handler) {
		twsAPIRateControl();
		recordOperationHistory("cancelRealtimeBars");
		_api.cancelRealtimeBars(handler);
	}
	public void reqCompletedOrders(ICompletedOrdersHandler handler) {
		twsAPIRateControl();
		recordOperationHistory("reqCompletedOrders");
		_api.reqCompletedOrders(handler);
	}
	public void placeOrModifyOrder(Contract contract, final Order order, final IOrderHandler handler) {
		twsAPIRateControl();
		recordOperationHistory("placeOrModifyOrder");
		_api.placeOrModifyOrder(contract, order, handler);
	}
	public void cancelOrder(int orderId, IOrderCancelHandler orderCancelHandler) {
		twsAPIRateControl();
		recordOperationHistory("cancelOrder " + orderId);

//		manualOrderCancelTime don't know what that mean
//		manualOrderCancelTime format is "20220314-19:00:00"
//		look EClient.cancelOrder and ref https://interactivebrokers.github.io/tws-api/basic_orders.html
//		Guess this is useless feature for this moment(2022-11-14), so set it to null
		_api.cancelOrder(orderId, new OrderCancel(), orderCancelHandler);
	}
	public void cancelAllOrders() {
		twsAPIRateControl();
		recordOperationHistory("cancelAllOrders");
		_api.cancelAllOrders(new OrderCancel());
	}
	public void reqContractDetails( Contract contract, final IContractDetailsHandler processor) {
		twsAPIRateControl();
		recordOperationHistory("reqContractDetails");
		_api.reqContractDetails(contract, processor);
	}
	public int reqTrackedContractDetails(Contract contract, TrackedContractDetailsCallback callback) {
		twsAPIRateControl();
		recordOperationHistory("reqContractDetailsToRedis");
		return _api.reqTrackedContractDetails(contract, callback);
	}
	public int reqSecDefOptParams(String underlyingSymbol, String futFopExchange,
			String underlyingSecType, int underlyingConId, TrackedSecDefOptParamsCallback callback) {
		twsAPIRateControl();
		recordOperationHistory("reqSecDefOptParams:" + underlyingSymbol + ":" + underlyingSecType + ":" + underlyingConId);
		return _api.reqTrackedSecDefOptParams(underlyingSymbol, futFopExchange, underlyingSecType, underlyingConId, callback);
	}
	public void reqContractDetailsToRedis(Contract contract, final ContractDetailsHandler processor, Long id) {
		int reqId = reqTrackedContractDetails(contract, (list, success) -> {
			processor.setexDetailList(list, id);
			if (success && !list.isEmpty()) {
				processor.contractDetails(list);
			}
		});
		if (reqId < 0) {
			processor.setexDetailList(java.util.Collections.emptyList(), id);
		}
	}
	public void reqAccountSummary(String group, AccountSummaryTag[] tags, ApiController.IAccountSummaryHandler handler) {
		twsAPIRateControl();
		recordOperationHistory("reqAccountSummary:");
		_api.reqAccountSummary(group, tags, handler);
	}
	public void cancelAccountSummary(ApiController.IAccountSummaryHandler handler) {
		twsAPIRateControl();
		recordOperationHistory("cancelAccountSummary");
		_api.cancelAccountSummary(handler);
	}
	public void cancelAccountSummaryByReqId(int reqId) {
		if (reqId <= 0) return;
		twsAPIRateControl();
		recordOperationHistory("cancelAccountSummaryByReqId:" + reqId);
		try {
			ApiConnection client = (ApiConnection) CLIENT_FIELD.get(_api);
			client.cancelAccountSummary(reqId);
		} catch (Exception e) {
			err("cancelAccountSummaryByReqId failed " + reqId + " " + e.getMessage());
		}
	}
	public  void reqOptionVolatility(Contract c, double optPrice, double underPrice, IOptHandler handler) {
		twsAPIRateControl();
		recordOperationHistory("reqOptionVolatility");
		_api.reqOptionVolatility(c, optPrice, underPrice, handler);
	}

	public void reqMktDataType(int marketDataType){
		twsAPIRateControl();
		recordOperationHistory("reqMktDataType");
		_api.reqMktDataType(marketDataType);
	}
}
