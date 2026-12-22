package com.avalok.ib.handler;

import static com.bitex.util.DebugUtil.*;

import com.ib.client.*;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.Pipeline;
import com.bitex.util.Redis;

import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.*;
import java.util.function.Consumer;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;

import com.avalok.ib.IBContract;
import com.avalok.ib.IBOrder;
import com.avalok.ib.GatewayController;
import com.avalok.ib.rm.RmOrderFeed;
import com.ib.controller.ApiController.ICompletedOrdersHandler;
import com.ib.controller.ApiController.ILiveOrderHandler;
import com.ib.controller.ApiController.ITradeReportHandler;

/**
 * Start-up:
 * Refresh all alive orders (complete snapshot), and history orders (may not contain those with 0 trade)
 * Setup hashmap at:
 * 		Redis/URANUS:{exchange}:{account}:O:{currency}-{symbol}
 * 		Redis/URANUS:{exchange}:{account}:O:{currency}-{symbol}@{expiry}
 * 		Redis/URANUS:{exchange}:{account}:O:{currency}-{symbol}@{expiry}@{multiplier}
 * Redis hashmap internal structure:
 * 		{ t -> timestamp }
 * 		{ id -> order_json }
 * 		{ client_oid -> order_json }
 * Then, mark OMS cache running with value '1' at:
 * 		Redis/URANUS:{exchange}:{account}:OMS
 * 
 * Work:
 * Keep receiving updates from AllOrderHandler
 * Broadcast order_json string at channel:
 * 		Redis/URANUS:{exchange}:{account}:O_channel
 * 
 * Tear-down:
 * mark OMS cache stopped by deleting key 't' in every hashmap Redis/URANUS:{exchange}:{account}:O:*
 */

public class AllOrderHandler implements ILiveOrderHandler,ICompletedOrdersHandler,ITradeReportHandler {
	private final GatewayController _ibController;
	public final String _twsName;
	protected OrderCache _allOrders = new OrderCache();
	// Tracks locally placed orders before IB sends the first openOrder/orderStatus so CANCEL_ORDER can still cancel them.
	private final ConcurrentHashMap<String, IBOrder> _pendingSubmittedByOMSId = new ConcurrentHashMap<>();
	protected static ConcurrentHashMap<String, String> KNOWN_EXCHANGES = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, JSONObject> result = new ConcurrentHashMap<>();
	private static final int MAX_TRADE_RESULT_SIZE = 10000;
	private RmOrderFeed rmFeed;
	private final ConcurrentHashMap<String, PendingComm> pendingComm = new ConcurrentHashMap<>();

    public AllOrderHandler(GatewayController ibController) {
		_ibController = ibController;
		_twsName = ibController.name();
	}

	/** Test only. Production uses {@link #AllOrderHandler(GatewayController)}. */
	AllOrderHandler() {
		_ibController = null;
		_twsName = null;
	}

	public void setRmOrderFeed(RmOrderFeed feed) {
		rmFeed = feed;
		if (feed != null) feed.setAccounts(() -> _ibController.accountList());
		ContractDetailsHandler.setRmDetailsListener(c -> {
			if (rmFeed != null) rmFeed.onContractUpdated(c);
		});
	}

	public void onRawOrderStatus(int orderId, String status, Decimal filled, Decimal remaining, double avgFillPrice, long permId) {
		IBOrder o = null;
		if (_processingOrder != null && _processingPermId != null && _processingPermId == permId)
			o = _processingOrder;
		if (o == null && orderId != 0) o = _allOrders.byId(orderId);
		if (o == null && permId != 0) o = _allOrders.byPermId(permId);
		if (o == null) return;
		rmLive(o, status, filled, remaining, avgFillPrice);
	}

	private void rmLive(IBOrder o, String ibStatus, Decimal filled, Decimal remaining, double avg) {
		if (rmFeed == null || o == null || o.order == null) return;
		rmFeed.onLive(o.contract, o.order, ibStatus, filled, remaining, avg);
	}

	////////////////////////////////////////////////////////////////
	// Cache utilities
	////////////////////////////////////////////////////////////////
	
	public IBOrder orderByOMSId(String id) {
		return _allOrders.byOMSId(id);
	}

	public void registerSubmittedOrder(IBOrder o) {
		if (o == null || o.orderId() == 0) return;
		String omsId = o.omsClientOID();
		if (omsId == null) return;
		// Double-check against _allOrders in case IB already confirmed the order on the inbound thread.
		if (_allOrders.byOMSId(omsId) == null) {
			_pendingSubmittedByOMSId.put(omsId, o);
			if (_allOrders.byOMSId(omsId) != null)
				_pendingSubmittedByOMSId.remove(omsId, o);
		}
	}

	public IBOrder pendingOrderByOMSId(String id) {
		return id == null ? null : _pendingSubmittedByOMSId.get(id);
	}

	public void writeToCacheAndOMS(IBOrder o) {
		String ex = omsExchange(o.contract);
		if (ex != null && KNOWN_EXCHANGES.containsKey(ex) == false) { // New exchange order received, mark its OMS status.
			KNOWN_EXCHANGES.put(ex, ex);
			for (String acc : _ibController.accountList()) {
				String k = "URANUS:"+ex+":"+acc+":OMS";
				info("Mark OMS started " + k);
				Redis.setex(k, 2764800, "1");
			}
		}
		_allOrders.recOrder(o);
		String clientOid = o.omsClientOID();
		if (clientOid != null) _pendingSubmittedByOMSId.remove(clientOid);
		if (!_omsInit) {
			warn("_omsInit is false, don't hurry to write until _omsInit");
			return;
		}
		Redis.exec(new Consumer<Jedis>() {
			@Override
			public void accept(Jedis r) { writeOMS(r, o); }
		});
		cacheAliveOrderId(o);
	}
	
	/** SMART routes use primaryExch as the OMS exchange so the key is not URANUS:SMART:... */
	private static String omsExchange(IBContract ibc) {
		String ex = ibc.exchange();
		if (ex == null) return null;
		if (ex.equals("SMART")) {
			String primary = ibc.primaryExch();
			if (primary != null && primary.length() > 0)
				return primary;
			warn("SMART without primaryExch, OMS key stays SMART for " + ibc.shownName());
		}
		return ex;
	}

	private void writeOMS(Jedis t, IBOrder o) {
		IBContract ibc = o.contract;
		String ex = omsExchange(ibc);
		if (ex == null) {
			warn(">>> OMS skip order with null exchange\n" + o);
			return;
		}

		String timeStr = "" + System.currentTimeMillis();
		JSONObject j = o.toOMSJSON();
		j.put("market", ex);
		String jstr = JSON.toJSONString(j);
		JSONObject pubJ = new JSONObject();
		String hmap = "URANUS:"+ex+":"+o.account()+":O:"+ibc.pair();
//		String pubChannel = "URANUS:"+ibc.exchange()+":"+o.account()+":O_channel";
		String pubChannel = "URANUS:ID:"+o.account()+":O_channel";
		String pubAccountChannel = "URANUS:"+o.account()+":O_channel";
		String hmapShort = "URANUS:"+ex+":"+o.account()+":O:";
		t.hdel(hmap, "0"); // Clear historical remained trash, could delete this after stable version released.
		if (o.omsClientOID() != null) {
			log(">>> OMS " + hmapShort + " / " + o.omsClientOID() + "\n" + o);
			t.hset(hmap, o.omsClientOID(), jstr);
			pubJ.put(o.omsClientOID(), jstr);
		} else if (o.omsAltId() != null) {
			log(">>> OMS " + hmapShort + " / " + o.omsAltId() + "\n" + o);
			t.hset(hmap, o.omsAltId(), jstr);
			pubJ.put(o.omsAltId(), jstr);
		} else {
			warn(">>> OMS " + hmapShort + " / ????? skip order with no ID\n" + o);
		}
		t.hset(hmap, "t", timeStr); // Mark latest updated timestamp.
		t.publish(pubChannel, JSON.toJSONString(pubJ));
		t.publish(pubAccountChannel, jstr);
	}

	public void teardownOMS(String reason) {
		err("Tear down OMS, reason " + reason);
		String[] exchanges = KNOWN_EXCHANGES.values().toArray(new String[0]);
		for (String acc : _ibController.accountList()) {
			for (String ex: exchanges) {
				String k = "URANUS:"+ex+":"+acc+":OMS";
				info("Mark OMS stopped " + k);
				Redis.del(k);
			}
		}
		err("Tear down OMS finished");
	}
	
	////////////////////////////////////////////////////////////////
	// ITradeReportHandler
	////////////////////////////////////////////////////////////////
	public void tradeReport(String tradeKey, Contract contract, Execution execution) {
		if (result.size() >= MAX_TRADE_RESULT_SIZE) {
			err("Trade result map exceeded max size: " + MAX_TRADE_RESULT_SIZE);
			int toRemove = MAX_TRADE_RESULT_SIZE / 2;
			result.entrySet().stream()
				.limit(toRemove)
				.map(Map.Entry::getKey)
				.forEach(result::remove);
		}

		IBContract ibc = new IBContract(contract);
        if (!result.containsKey(tradeKey)) {
            result.put(tradeKey, new JSONObject());
        }
        JSONObject j = result.get(tradeKey);
        j.put("orderId", execution.orderId());
        j.put("clientId", execution.clientId());
        j.put("execId", execution.execId());
        j.put("time", execution.time());
        j.put("acctNumber", execution.acctNumber());
        j.put("exchange", execution.exchange());
        j.put("side", execution.side());
        j.put("shares", execution.shares().longValue());
        j.put("price", execution.price());
        j.put("permId", execution.permId());
        j.put("liquidation", execution.liquidation());
        j.put("cumQty", execution.cumQty().longValue());
        j.put("avgPrice", execution.avgPrice());

        j.put("orderRef", resolveExecutionOrderRef(execution));
        j.put("evRule", execution.evRule());
        j.put("evMultiplier", execution.evMultiplier());
        j.put("modelCode", execution.modelCode());
        j.put("lastLiquidity", execution.lastLiquidityStr());
//		Redis.exec(new Consumer<Jedis>() {
//			@Override
//			public void accept(Jedis t) {
////				String key = "TradeReport:"+ibc.exchange()+":"+execution.acctNumber()+":O:"+ibc.pair();
//				String key = "TradeReport:"+execution.acctNumber();
//				String pubAccountChannel = "TradeReport:"+execution.acctNumber()+":channel";
//				JSONObject j = new JSONObject();
//				j.put("orderId", execution.orderId());
//				j.put("clientId", execution.clientId());
//				j.put("execId", execution.execId());
//				j.put("time", execution.time());
//				j.put("acctNumber", execution.acctNumber());
//				j.put("exchange", execution.exchange());
//				j.put("side", execution.side());
//				j.put("shares", execution.shares().longValue());
//				j.put("price", execution.price());
//				j.put("permId", execution.permId());
//				j.put("liquidation", execution.liquidation());
//				j.put("cumQty", execution.cumQty().longValue());
//				j.put("avgPrice", execution.avgPrice());
//				j.put("orderRef", execution.orderRef());
//				j.put("evRule", execution.evRule());
//				j.put("evMultiplier", execution.evMultiplier());
//				j.put("modelCode", execution.modelCode());
//				j.put("lastLiquidity", execution.lastLiquidityStr());
//
//				t.hset(key, tradeKey, j.toJSONString());
//				t.publish(pubAccountChannel, j.toJSONString());
//			}
//		});

		log("<-- tradeReport() " + tradeKey + " " + ibc.shownName() + execution.cumQty() + "@" + execution.price());
		if (rmFeed != null && execution.permId() != 0) {
			String ref = j.getString("orderRef");
			if (ref == null || ref.isEmpty()) ref = "tws:" + execution.permId();
			rmFeed.onExecution(ref, execution.cumQty(), execution.avgPrice());
			PendingComm pending = pendingComm.remove(tradeKey);
			if (pending != null) rmFeed.onCommission(ref, pending.amount, pending.currency);
		}
		persistTrade(tradeKey, j);
	}
	public void tradeReportEnd() {
		flushTrades();
		log("<-- tradeReportEnd");
		// A report end from before this connection asked for executions must not reconcile.
		if (_execRequested && rmFeed != null) rmFeed.onExecutionsEnded();
	}

	public void commissionAndFeesReport(String tradeKey, CommissionAndFeesReport commissionReport) {
        if (!result.containsKey(tradeKey)) {
            result.put(tradeKey, new JSONObject());
        }
        JSONObject j = result.get(tradeKey);
        j.put("commission", commissionReport.commissionAndFees());
        j.put("execId", commissionReport.execId());
        j.put("currency", commissionReport.currency());
        j.put("realizedPNL", commissionReport.realizedPNL());
        j.put("yield", commissionReport.yield());
        j.put("yieldRedemptionDate", commissionReport.yieldRedemptionDate());
		if (rmFeed != null) {
			String ref = j.getString("orderRef");
			Long perm = j.getLong("permId");
			if ((ref == null || ref.isEmpty()) && perm != null && perm != 0L) ref = "tws:" + perm;
			if (perm != null && perm == 0L) {
				// permId 0 has no stable orderRef
			} else if (ref != null && !ref.isEmpty()) {
				rmFeed.onCommission(ref, commissionReport.commissionAndFees(), commissionReport.currency());
			} else {
				pendingComm.put(tradeKey, new PendingComm(commissionReport.commissionAndFees(), commissionReport.currency()));
			}
		}
		persistTrade(tradeKey, j);
    }

	public String resolveExecutionOrderRef(Execution execution) {
		IBOrder execOrder = findExecOrder(execution);
		String published = execOrder == null ? null : execOrder.orderRef();
		return published != null ? published : execution.orderRef();
	}

	private IBOrder findExecOrder(Execution execution) {
		if (execution.permId() == 0) return null;
		IBOrder execOrder = _allOrders.byPermId(execution.permId());
		if (execOrder == null && _processingOrder != null
				&& _processingPermId != null && _processingPermId == execution.permId())
			execOrder = _processingOrder;
		return execOrder;
	}

	private void persistTrade(String tradeKey, JSONObject j) {
		String acctNumber = j.getString("acctNumber");
		if (acctNumber == null) return;
		j.put("tradeKey", tradeKey);
		Redis.exec(t -> t.hset("TradeReport:" + acctNumber, tradeKey, j.toJSONString()));
	}

	private void flushTrades() {
		Redis.exec(t -> {
			result.forEach((tradeKey, v) -> {
				String acctNumber = v.getString("acctNumber");
				if (acctNumber == null) return;
				v.put("tradeKey", tradeKey);
				t.hset("TradeReport:" + acctNumber, tradeKey, v.toJSONString());
			});
		});
	}
	
	////////////////////////////////////////////////////////////////
	// ICompletedOrdersHandler
	////////////////////////////////////////////////////////////////
	protected ConcurrentLinkedQueue<IBOrder> _recvCompletedOrder = new ConcurrentLinkedQueue<>();
//	protected OrderCache _deadOrders = new OrderCache();
	@Override
	public void completedOrder(Contract contract, Order order, OrderState orderState) {
		IBOrder o = new IBOrder(contract, order, orderState);
		o.setCompleted();
		log("<-- completedOrder:\n" + o);
		writeToCacheAndOMS(o);
		if (rmFeed != null && orderState != null) {
			String st = orderState.getStatus();
			if (st == null || st.isEmpty()) st = orderState.completedStatus();
			rmFeed.onCompleted(contract, order, st);
		}
		_recvCompletedOrder.add(o);
	}

	@Override
	public void completedOrdersEnd() {
		log("<-- completedOrder END");
		_allOrders.recOrders(_recvCompletedOrder.toArray(new IBOrder[0]));
		_recvCompletedOrder.clear();
		_deadOrderInit = true;
		if (!_omsInit && _aliveOrderInit) initOMS();
		if (rmFeed != null) rmFeed.onCompletedEnded();
		requestExecutionsAfterSnapshots();
	}
	
	////////////////////////////////////////////////////////////////
	// ILiveOrderHandler
	// For order data, a openOrder() followed by orderStatus() is most common case.
	// For others, a openOrder(), a orderStatus(), then handle().
	// Keep updating a temporary _processingOrderId in openOrder() for possible lateral orderStatus() and handle()
	////////////////////////////////////////////////////////////////
	private ConcurrentLinkedQueue<IBOrder> _recvOpenOrders = new ConcurrentLinkedQueue<>();
//	private OrderCache _aliveOrders = new OrderCache();
	private Integer _processingOrderId = null;
	private Long _processingPermId = null;
	private IBOrder _processingOrder = null; // Cross validation
	private Set<String> _aliveOids = ConcurrentHashMap.newKeySet();
	@Override
	public void openOrder(Contract contract, Order order, OrderState orderState) {
		IBOrder o = new IBOrder(contract, order, orderState);
		// Order info is not full yet, need wait orderStatus() to print.
		// log("<-- openOrder:\n" + o);
		log("<-- openOrder: " + o.permId());
		_processingOrderId = o.orderId();
		_processingPermId = o.permId();
		_processingOrder = o;
		// Don't record this order now, not enough detail yet.
		// leave job to orderStatus()
		cacheAliveOrderId(o);
		if (rmFeed != null)
			rmFeed.onLive(contract, order, orderState == null ? null : orderState.getStatus(),
					order.filledQuantity(), Decimal.INVALID, 0d);
	}

	private void cacheAliveOrderId(IBOrder o) {
		String oid = o.omsClientOID();
		if (oid == null) oid = o.omsAltId();
		if (oid == null) return;

		boolean changed;
		Boolean isAlive = o.isAlive();

		if (isAlive == null || isAlive) {
			changed = _aliveOids.add(oid);
		}
		else {
			changed = _aliveOids.remove(oid);
		}

		if (changed) {
			String setexAliveOidKey =  "IBGateway:" + _ibController.name() + ":AliveOid";
			Redis.setex(setexAliveOidKey, 2764800, JSON.toJSONString(_aliveOids.toArray()));
		}
	}

	@Override
	public void orderStatus(
			int orderId, OrderStatus status, Decimal filled,
			Decimal remaining, double avgFillPrice,
			long permId, int parentId, double lastFillPrice,
			int clientId, String whyHeld, double mktCapPrice) {
		// Also require _processingOrder. A leftover _processingPermId after openOrderEnd would NPE.
		if (_processingOrder != null && _processingPermId != null && _processingPermId == permId) {
			log("<-- orderStatus() _processingOrder orderId " + orderId + " permId " + permId);
			if (_processingOrder.orderId() == 0) {
				// GTC order orderId on openOrder() will init to 0
				_processingOrder.order.orderId(orderId);
			}
			// full log in setStatus() already.
			_processingOrder.setStatus(orderId, status, filled, remaining, avgFillPrice, permId, parentId, lastFillPrice, clientId, whyHeld, mktCapPrice);
			_recvOpenOrders.add(_processingOrder);
			writeToCacheAndOMS(_processingOrder);
			rmLive(_processingOrder, status.name(), filled, remaining, avgFillPrice);
		} else {
			log("<-- orderStatus() search _allOrders orderId " + orderId + " permId " + permId);
			IBOrder o = orderId != 0 ? _allOrders.byId(orderId) : null;
			if (o == null && permId != 0)
				o = _allOrders.byPermId(permId);
			if (o == null) {
				err("orderStatus() Unexpected orderId " + orderId + " permId " + permId + ", not " + _processingOrderId);
				return;
			}
			o.setStatus(orderId, status, filled, remaining, avgFillPrice, permId, parentId, lastFillPrice, clientId, whyHeld, mktCapPrice);

			writeToCacheAndOMS(o);
			rmLive(o, status.name(), filled, remaining, avgFillPrice);
		}
	}

	/**
	 * All message would come here first, then sent to _ibController.message()
	 */
	@Override
	public void handle(int orderId, int errorCode, String errorMsg) {
		if (orderId >= 10000000 ) // the orderId means API reqId
			return;
		boolean process = false;
		IBOrder o = null;
		if (_processingOrderId != null && _processingOrderId == orderId) {
			o = _processingOrder;
			process = true;
		} else {
			o = _allOrders.byId(orderId);
			if (o != null) process = true;
		}
		if (! process) {
			if (orderId != -1) // Very common server message ID
				err("<-- can't find order [" + orderId + "]:" + errorCode + "," + errorMsg);
			return;
		}
		JSONObject j = new JSONObject();
		j.put("type", "order_error");
		j.put("orderId", orderId);
		j.put("permId", o.permId());
		j.put("client_oid", o.omsClientOID());
		j.put("code", errorCode);
		j.put("msg", errorMsg);
		boolean printMsg = true;
		// mark order status.
		switch(errorCode) {
		case 161: // Cancel attempted when order is not in a cancellable state. The order is still live.
			log(o);
			err("<-- Not cancellable " + errorMsg);
			break;
		case 201: // code:201, msg:Order rejected - reason:
			o.setRejected(errorMsg);
			writeToCacheAndOMS(o);
			rmLive(o, "Rejected", o.order.filledQuantity(), Decimal.INVALID, 0d);
			break;
		case 202: // code:202, msg:Order Canceled - reason:
			o.setCancelled(errorMsg);
			writeToCacheAndOMS(o);
			rmLive(o, "Cancelled", o.order.filledQuantity(), Decimal.INVALID, 0d);
			break;
		case 399: // Order error: check them by message
			if (errorMsg.contains("Warning: your order will not be placed at the exchange until "))
				break; // Pre-market warning; the order is still live.
			log(o);
			err("<-- broadcast error for order [" + o.omsClientOID() + "]\norder id [" + orderId + "]:" + errorCode + "," + errorMsg);
			_ibController.ack(j);
			printMsg = false;
			break;
		case 10147: // OrderId 51 that needs to be cancelled is not found.
			o.setCancelled(errorMsg);
			writeToCacheAndOMS(o);
			rmLive(o, "Cancelled", o.order.filledQuantity(), Decimal.INVALID, 0d);
			break;
		case 10148: // OrderId 51 that needs to be cancelled cannot be cancelled, state: Cancelled.
			o.setCancelled(errorMsg);
			writeToCacheAndOMS(o);
			rmLive(o, "Cancelled", o.order.filledQuantity(), Decimal.INVALID, 0d);
			break;
		case 10198: // Order bound is rejected: No such order
			o.setCancelled(errorMsg);
			writeToCacheAndOMS(o);
			rmLive(o, "Cancelled", o.order.filledQuantity(), Decimal.INVALID, 0d);
			break;
		default:
			log(o);
			// Should be some kind of error, let clients know.
			err("<-- broadcast error for order [" + o.omsClientOID() + "]\norder id [" + orderId + "]:" + errorCode + "," + errorMsg);
			_ibController.ack(j);
			printMsg = false;
			break;
		}
		// o includes errorMsg
		if (printMsg == false)
			;
		else if (errorMsg.length() > 20)
			info("<-- order msg for [" + orderId + "]," + errorCode + " " + errorMsg.substring(0, 19) + "...\n" + o);
		else
			info("<-- order msg for [" + orderId + "]," + errorCode + " " + errorMsg + "...\n" + o);
		// info("<-- order msg for [" + orderId + "]," + errorCode + "," + errorMsg);
		// Tell _ibController this message is processed.
		_ibController.lastAckErrorID = orderId;
		_ibController.lastAckErrorCode = errorCode;
		_ibController.lastAckErrorMsg = errorMsg;
	}

	@Override
	public void openOrderEnd() {
		log("<-- openOrder END");
		_processingOrderId = null;
		_processingPermId = null;
		_processingOrder = null;
		_allOrders.recOrders(_recvOpenOrders.toArray(new IBOrder[0]));
		_recvOpenOrders.clear();
		_aliveOrderInit = true;
//		if (!_omsInit && _deadOrderInit) initOMS();
		if (!_omsInit) initOMS();
		if (rmFeed != null) rmFeed.onOpenEnded();
		requestExecutionsAfterSnapshots();
	}


	////////////////////////////////////////////////////////////////
	// initOMS, normally do this when TWS is connected or reconnected
	////////////////////////////////////////////////////////////////
	public void resetStatus() {
		info("Reset AllOrderHandler status");
		_omsInit = false;
		_aliveOrderInit = false;
		_deadOrderInit = false;
		_processingOrderId = null;
		_processingPermId = null;
		_processingOrder = null;
		_recvOpenOrders.clear();
//		_aliveOrders = new OrderCache();
		_recvCompletedOrder.clear();
//		_deadOrders = new OrderCache();
		_allOrders = new OrderCache();
		_pendingSubmittedByOMSId.clear();
		pendingComm.clear();
		_execRequested = false;
		if (rmFeed != null) rmFeed.beginReconnect();
	}
	/**
	 * Execute after _aliveOrderInit and _deadOrderInit becomes true.
	 * _deadOrders and _aliveOrders only represents snapshot after receiving updates.
	 * New placed/rejected order after snapshot might not be contained.
	 */
	private boolean _aliveOrderInit = false;
	private boolean _deadOrderInit = false;
	private boolean _omsInit = false;
	private boolean _execRequested = false;

	/** One reqExecutions after both snapshots. resetStatus clears the flag. */
	private void requestExecutionsAfterSnapshots() {
		if (!_aliveOrderInit || !_deadOrderInit || _execRequested) return;
		_execRequested = true;
		_ibController.requestExecutions();
	}

	private void initOMS() {
		if (_omsInit) {
			err("Should not call initOMS() when _omsInit is true");
			return;
		}
//		if (!_aliveOrderInit || !_deadOrderInit) {
//			err("Should not call initOMS() when _aliveOrderInit " + _aliveOrderInit + " _deadOrderInit " + _deadOrderInit);
//			return;
//		}
		_omsInit = true;
		info("Init OMS now");
		final Collection<IBOrder> orders = _allOrders.orders();
		Redis.exec(new Consumer<Jedis>() {
			@Override
			public void accept(Jedis r) {
				int ct = 1;
				for(IBOrder o : orders) {
					writeOMS(r, o);
					String ex = omsExchange(o.contract);
					if (ex != null) KNOWN_EXCHANGES.put(ex, ex);
					ct += 1;
				}
				info("OMS init with " + ct + "  orders");
				String[] exchanges = KNOWN_EXCHANGES.values().toArray(new String[0]);
				for (String acc : _ibController.accountList()) {
					for (String ex: exchanges) {
						String k = "URANUS:"+ex+":"+acc+":OMS";
						info("Mark OMS running " + k);
						Redis.setex(k, 2764800, "1");
					}
				}
			}
		});
	}

	private static final class PendingComm {
		final double amount;
		final String currency;
		PendingComm(double amount, String currency) {
			this.amount = amount;
			this.currency = currency;
		}
	}
}

class OrderCache {
	private Map<String, IBOrder> _orderByOMSId = new ConcurrentHashMap<>();
	private Map<Integer, IBOrder> _orderById = new ConcurrentHashMap<>();
	private Map<Long, IBOrder> _orderByPermId = new ConcurrentHashMap<>();
	OrderCache() {}
	void recOrders(IBOrder[] list) {
		for (IBOrder o : list) recOrder(o);
	}
	void recOrder(IBOrder o) {
		String omsId = o.omsId();
		if (omsId != null) _orderByOMSId.put(omsId, o);
		// GTC openOrder often arrives with orderId 0. Do not key on 0 or orders overwrite each other.
		if (o.orderId() != 0) _orderById.put(o.orderId(), o);
		if (o.permId() != 0) _orderByPermId.put(o.permId(), o);
	}
	IBOrder byId(int id) { return _orderById.get(id); }
	IBOrder byPermId(long permId) { return _orderByPermId.get(permId); }
	IBOrder byOMSId(String id) { return _orderByOMSId.get(id); }
	Collection<IBOrder> orders() { return _orderByOMSId.values(); }
}
