package com.avalok.ib.handler;

import java.lang.reflect.Constructor;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.Assert;
import org.junit.Test;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.avalok.ib.IBOrder;
import com.avalok.ib.rm.MemoryRmStore;
import com.avalok.ib.rm.RmKeys;
import com.avalok.ib.rm.RmOrderFeed;
import com.ib.client.Contract;
import com.ib.client.Decimal;
import com.ib.client.Execution;
import com.ib.client.Order;
import com.ib.client.OrderState;

public class TradeReportHandlerTest {

	@Test
	public void manualTradeReportUsesCachedChildExternalRefAndFallsBackWhenUnknown() {
		AllOrderHandler allOrders = new AllOrderHandler();
		Contract contract = futContract();

		Order child = new Order();
		child.orderId(2);
		child.permId(812216931L);
		child.parentId(1);
		child.parentPermId(812216930L);
		child.orderRef("api_scale_1792635490740");
		child.action("SELL");
		child.totalQuantity(Decimal.get(5));
		child.lmtPrice(7765.0);
		allOrders._allOrders.recOrder(new IBOrder(contract, child, emptyOrderState()));

		Map<String, String> written = new LinkedHashMap<>();
		TradeReportHandler handler = new TradeReportHandler(
				allOrders::resolveExecutionOrderRef,
				(key, tradeKey, json) -> written.put(key + "|" + tradeKey, json));

		Execution childExec = execution(2, 812216931L, "api_scale_1792635490740", "DU123456", "exec-1");
		handler.tradeReport("tk-child", contract, childExec);

		Execution unknownExec = execution(9, 999999L, "api_scale_unknown", "DU123456", "exec-2");
		handler.tradeReport("tk-unknown", contract, unknownExec);
		handler.tradeReportEnd();

		JSONObject childJson = JSON.parseObject(written.get("TradeReport:DU123456|tk-child"));
		Assert.assertEquals("api_scale_1792635490740@812216931", childJson.getString("orderRef"));

		JSONObject unknownJson = JSON.parseObject(written.get("TradeReport:DU123456|tk-unknown"));
		Assert.assertEquals("api_scale_unknown", unknownJson.getString("orderRef"));
	}

	@Test
	public void manualTradeReportEndDoesNotTriggerRmReconcile() {
		MemoryRmStore store = new MemoryRmStore();
		RmOrderFeed rmFeed = new RmOrderFeed(store, () -> 1_760_000_000_000L);
		AllOrderHandler allOrders = new AllOrderHandler();
		allOrders.setRmOrderFeed(rmFeed);
		rmFeed.setAccounts(() -> Collections.singletonList("DU123456"));
		store.hset(RmKeys.open("DU123456"), "api_stale_1",
				"{\"orderRef\":\"api_stale_1\",\"account\":\"DU123456\",\"status\":\"new\",\"remainedQty\":5,\"updateTimeMs\":1000}");

		rmFeed.beginReconnect();
		rmFeed.onOpenEnded();
		rmFeed.onCompletedEnded();
		store.clearOps();

		Map<String, String> written = new LinkedHashMap<>();
		TradeReportHandler handler = new TradeReportHandler(
				allOrders::resolveExecutionOrderRef,
				(key, tradeKey, json) -> written.put(key + "|" + tradeKey, json));

		handler.tradeReport("tk-1", futContract(), execution(3, 777L, "api_other", "DU123456", "exec-3"));
		handler.tradeReportEnd();

		Assert.assertNotNull(store.peek(RmKeys.open("DU123456"), "api_stale_1"));
		Assert.assertTrue(store.snapshot().isEmpty());
	}

	private static Contract futContract() {
		Contract c = new Contract();
		c.conid(123456);
		c.symbol("MES");
		c.secType("FUT");
		c.currency("USD");
		c.exchange("CME");
		c.lastTradeDateOrContractMonth("20261218");
		c.multiplier("5");
		return c;
	}

	private static Execution execution(int orderId, long permId, String orderRef, String account, String execId) {
		Execution e = new Execution();
		e.orderId(orderId);
		e.permId(permId);
		e.orderRef(orderRef);
		e.acctNumber(account);
		e.execId(execId);
		e.exchange("CME");
		e.side("SLD");
		e.shares(Decimal.get(5));
		e.cumQty(Decimal.get(5));
		e.price(7765.0);
		e.avgPrice(7765.0);
		return e;
	}

	private static OrderState emptyOrderState() {
		try {
			Constructor<OrderState> c = OrderState.class.getDeclaredConstructor();
			c.setAccessible(true);
			return c.newInstance();
		} catch (Exception e) {
			throw new RuntimeException(e);
		}
	}
}
