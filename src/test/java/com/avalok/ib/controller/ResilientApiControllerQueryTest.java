package com.avalok.ib.controller;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Assert;
import org.junit.Test;

import com.ib.client.Contract;
import com.ib.client.ContractDetails;
import com.ib.controller.ApiController.IConnectionHandler;

public class ResilientApiControllerQueryTest {

	/** Test double: captures connection messages without opening a TWS socket. Production uses BaseIBController. */
	private static final class RecordingConnectionHandler implements IConnectionHandler {
		final List<Integer> errorCodes = new ArrayList<>();
		@Override public void connected() {}
		@Override public void disconnected() {}
		@Override public void accountList(List<String> list) {}
		@Override public void error(Exception e) {}
		@Override public void message(int id, long errorTime, int errorCode, String errorMsg, String advancedOrderRejectJson) {
			errorCodes.add(errorCode);
		}
		@Override public void show(String string) {}
	}

	@Test
	public void secDefOptParamsNormalCompletionRemovesPendingAndIsIdempotent() {
		RecordingConnectionHandler conn = new RecordingConnectionHandler();
		ResilientApiController ctrl = new ResilientApiController(conn, null, null);
		List<String> tradingClasses = new ArrayList<>();
		AtomicInteger endCount = new AtomicInteger();
		AtomicBoolean lastSuccess = new AtomicBoolean();

		ctrl.registerTrackedSecDefOptParamsForTest(101, new IBApiController.TrackedSecDefOptParamsCallback() {
			@Override
			public void onParam(String exchange, int underlyingConId, String tradingClass,
					String multiplier, Set<String> expirations, Set<Double> strikes) {
				tradingClasses.add(tradingClass);
			}

			@Override
			public void onEnd(boolean success) {
				endCount.incrementAndGet();
				lastSuccess.set(success);
			}
		});

		ctrl.securityDefinitionOptionalParameter(101, "CBOE", 416904, "SPX", "100",
				Collections.singleton("20261218"), Collections.singleton(5000.0));
		ctrl.securityDefinitionOptionalParameter(101, "CBOE", 416904, "SPXW", "100",
				Collections.singleton("20261224"), Collections.singleton(5050.0));
		ctrl.securityDefinitionOptionalParameterEnd(101);
		ctrl.failAllPendingQueries();

		Assert.assertEquals(2, tradingClasses.size());
		Assert.assertEquals(1, endCount.get());
		Assert.assertTrue(lastSuccess.get());
		Assert.assertEquals(0, ctrl.pendingQueryCount());
	}

	@Test
	public void secDefOptParamsErrorFinishesImmediatelyAndForwardsError() {
		RecordingConnectionHandler conn = new RecordingConnectionHandler();
		ResilientApiController ctrl = new ResilientApiController(conn, null, null);
		AtomicInteger endCount = new AtomicInteger();
		AtomicBoolean lastSuccess = new AtomicBoolean(true);

		ctrl.registerTrackedSecDefOptParamsForTest(202, new IBApiController.TrackedSecDefOptParamsCallback() {
			@Override
			public void onParam(String exchange, int underlyingConId, String tradingClass,
					String multiplier, Set<String> expirations, Set<Double> strikes) {}

			@Override
			public void onEnd(boolean success) {
				endCount.incrementAndGet();
				lastSuccess.set(success);
			}
		});

		ctrl.error(202, 0L, 200, "No security definition has been found", null);
		ctrl.securityDefinitionOptionalParameterEnd(202);

		Assert.assertEquals(1, endCount.get());
		Assert.assertFalse(lastSuccess.get());
		Assert.assertEquals(0, ctrl.pendingQueryCount());
		Assert.assertEquals(Collections.singletonList(200), conn.errorCodes);
	}

	@Test
	public void contractDetailsNormalCompletionAndErrorAndFailAllPending() {
		RecordingConnectionHandler conn = new RecordingConnectionHandler();
		ResilientApiController ctrl = new ResilientApiController(conn, null, null);

		List<ContractDetails> okList = new ArrayList<>();
		AtomicBoolean okFlag = new AtomicBoolean();
		ctrl.registerTrackedContractDetailsForTest(301, (list, success) -> {
			okList.addAll(list);
			okFlag.set(success);
		});

		Contract c = new Contract();
		c.conid(12345);
		ContractDetails cd = new ContractDetails();
		cd.contract(c);
		ctrl.contractDetails(301, cd);
		ctrl.contractDetailsEnd(301);

		Assert.assertEquals(1, okList.size());
		Assert.assertTrue(okFlag.get());

		AtomicInteger errCount = new AtomicInteger();
		AtomicBoolean errSuccess = new AtomicBoolean(true);
		List<ContractDetails> errList = new ArrayList<>();
		ctrl.registerTrackedContractDetailsForTest(302, (list, success) -> {
			errCount.incrementAndGet();
			errSuccess.set(success);
			errList.addAll(list);
		});
		ctrl.contractDetails(302, cd);
		ctrl.error(302, 0L, 200, "No security definition", null);
		Assert.assertEquals(1, errCount.get());
		Assert.assertFalse(errSuccess.get());
		Assert.assertTrue(errList.isEmpty());

		AtomicInteger disconnectCount = new AtomicInteger();
		AtomicBoolean disconnectSuccess = new AtomicBoolean(true);
		ctrl.registerTrackedContractDetailsForTest(303, (list, success) -> {
			disconnectCount.incrementAndGet();
			disconnectSuccess.set(success);
		});
		AtomicInteger sdpDisconnectCount = new AtomicInteger();
		ctrl.registerTrackedSecDefOptParamsForTest(304, new IBApiController.TrackedSecDefOptParamsCallback() {
			@Override
			public void onParam(String exchange, int underlyingConId, String tradingClass,
					String multiplier, Set<String> expirations, Set<Double> strikes) {}
			@Override
			public void onEnd(boolean success) {
				sdpDisconnectCount.incrementAndGet();
				Assert.assertFalse(success);
			}
		});

		ctrl.failAllPendingQueries();
		ctrl.failAllPendingQueries();

		Assert.assertEquals(1, disconnectCount.get());
		Assert.assertFalse(disconnectSuccess.get());
		Assert.assertEquals(1, sdpDisconnectCount.get());
		Assert.assertEquals(0, ctrl.pendingQueryCount());
	}

	@Test
	public void connectionClosedFailsPendingQueriesAndForwardsDisconnect() {
		AtomicInteger disconnectCallbacks = new AtomicInteger();
		IConnectionHandler conn = new IConnectionHandler() {
			@Override public void connected() {}
			@Override public void disconnected() { disconnectCallbacks.incrementAndGet(); }
			@Override public void accountList(List<String> list) {}
			@Override public void error(Exception e) {}
			@Override public void message(int id, long errorTime, int errorCode, String errorMsg, String advancedOrderRejectJson) {}
			@Override public void show(String string) {}
		};
		ResilientApiController ctrl = new ResilientApiController(conn, null, null);
		AtomicInteger cdEnded = new AtomicInteger();
		AtomicInteger sdpEnded = new AtomicInteger();

		ctrl.registerTrackedContractDetailsForTest(401, (list, success) -> {
			cdEnded.incrementAndGet();
			Assert.assertFalse(success);
			Assert.assertTrue(list.isEmpty());
		});
		ctrl.registerTrackedSecDefOptParamsForTest(402, new IBApiController.TrackedSecDefOptParamsCallback() {
			@Override public void onParam(String e, int c, String tc, String m, Set<String> ex, Set<Double> st) {}
			@Override public void onEnd(boolean success) {
				sdpEnded.incrementAndGet();
				Assert.assertFalse(success);
			}
		});

		ctrl.connectionClosed();
		ctrl.failAllPendingQueries();

		Assert.assertEquals(1, cdEnded.get());
		Assert.assertEquals(1, sdpEnded.get());
		Assert.assertEquals(1, disconnectCallbacks.get());
		Assert.assertEquals(0, ctrl.pendingQueryCount());
	}

	@Test
	public void allocateReqIdIncrementsMonotonicallyAndDisconnectedReturnsNegative() {
		RecordingConnectionHandler conn = new RecordingConnectionHandler();
		ResilientApiController ctrl = new ResilientApiController(conn, null, null);

		int a = ctrl.allocateReqId();
		int b = ctrl.allocateReqId();
		Assert.assertEquals(a + 1, b);
		Assert.assertFalse(ctrl.isClientConnected());
		Assert.assertEquals(-1, ctrl.reqTrackedContractDetails(new Contract(), (list, success) -> {}));
		Assert.assertEquals(-1, ctrl.reqTrackedSecDefOptParams("AAPL", "", "STK", 265598,
				new IBApiController.TrackedSecDefOptParamsCallback() {
					@Override public void onParam(String e, int c, String tc, String m, Set<String> ex, Set<Double> st) {}
					@Override public void onEnd(boolean s) {}
				}));
	}
}
