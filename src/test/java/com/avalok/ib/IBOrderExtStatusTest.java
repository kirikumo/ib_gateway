package com.avalok.ib;

import java.lang.reflect.Constructor;

import org.junit.Assert;
import org.junit.Test;

import com.alibaba.fastjson.JSONObject;
import com.ib.client.Contract;
import com.ib.client.Decimal;
import com.ib.client.Order;
import com.ib.client.OrderState;
import com.ib.client.OrderStatus;

public class IBOrderExtStatusTest {

	@Test
	public void workingStatusClearsRejectLabel() {
		IBOrder order = order();
		order.setRejected("Order rejected - reason:Modify Mismatch on field # 6461");
		order.order.lmtPrice(447.27);
		order.setStatus(OrderStatus.Submitted, Decimal.ZERO, Decimal.get(1), 0d, 31L, 0, 0d, 0, "", 0d);

		JSONObject json = order.toOMSJSON();
		Assert.assertEquals("Submitted", json.getString("status"));
		Assert.assertFalse(json.toJSONString().contains("Modify Mismatch"));
		Assert.assertEquals(447.27, json.getDoubleValue("p"), 0d);
		Assert.assertEquals(1L, json.getLongValue("remained_qty"));
	}

	@Test
	public void inactiveAndCancelledKeepRejectLabel() {
		IBOrder inactive = order();
		inactive.setRejected("Order rejected - reason:Modify Mismatch");
		inactive.setStatus(OrderStatus.Inactive, Decimal.ZERO, Decimal.get(1), 0d, 32L, 0, 0d, 0, "", 0d);
		JSONObject inactiveJson = inactive.toOMSJSON();
		Assert.assertEquals("Rejected", inactiveJson.getString("status"));
		Assert.assertEquals("Order rejected - reason:Modify Mismatch", inactiveJson.getString("extMsg"));

		IBOrder cancelled = order();
		cancelled.setRejected("Order rejected - reason:Modify Mismatch");
		cancelled.setStatus(OrderStatus.Cancelled, Decimal.ZERO, Decimal.get(1), 0d, 33L, 0, 0d, 0, "", 0d);
		JSONObject cancelledJson = cancelled.toOMSJSON();
		Assert.assertEquals("Rejected", cancelledJson.getString("status"));
		Assert.assertEquals("Order rejected - reason:Modify Mismatch", cancelledJson.getString("extMsg"));
	}

	private static IBOrder order() {
		Contract contract = new Contract();
		contract.symbol("AAPL");
		contract.secType("STK");
		contract.currency("USD");
		contract.exchange("SMART");

		Order order = new Order();
		order.action("BUY");
		order.orderType("LMT");
		order.totalQuantity(Decimal.get(1));
		order.lmtPrice(440d);
		order.orderRef("uranus_ext");
		return new IBOrder(contract, order, orderState());
	}

	private static OrderState orderState() {
		try {
			Constructor<OrderState> constructor = OrderState.class.getDeclaredConstructor();
			constructor.setAccessible(true);
			return constructor.newInstance();
		} catch (Exception e) {
			throw new RuntimeException(e);
		}
	}
}
