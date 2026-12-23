package com.avalok.ib.controller;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import com.ib.client.Contract;
import com.ib.client.ContractDetails;
import com.ib.client.Decimal;
import com.ib.client.EJavaSignal;
import com.ib.client.EReader;
import com.ib.client.EReaderSignal;
import com.ib.controller.ApiConnection.ILogger;
import com.ib.controller.ApiController;

/**
 * Leave the vendored ApiController alone. Override connect() and replace the private
 * startMsgProcessingThread with an inbound thread that survives Error, and track
 * reqSecDefOptParams / reqContractDetailsToRedis safely outside ApiController's HashMaps.
 */
final class ResilientApiController extends ApiController {
	static volatile RawOrderStatusListener rawOrderStatusListener;

	private static final Field REQ_ID_FIELD;
	static {
		try {
			REQ_ID_FIELD = ApiController.class.getDeclaredField("m_reqId");
			REQ_ID_FIELD.setAccessible(true);
		} catch (Exception e) {
			throw new ExceptionInInitializerError(e);
		}
	}

	private static final class PendingContractDetails {
		private final List<ContractDetails> list = new ArrayList<>();
		private final IBApiController.TrackedContractDetailsCallback callback;
		private final AtomicBoolean finished = new AtomicBoolean(false);

		PendingContractDetails(IBApiController.TrackedContractDetailsCallback callback) {
			this.callback = callback;
		}

		synchronized void add(ContractDetails detail) {
			if (!finished.get()) {
				list.add(detail);
			}
		}

		void finish(boolean success) {
			if (!finished.compareAndSet(false, true)) {
				return;
			}
			List<ContractDetails> result;
			synchronized (this) {
				result = success ? new ArrayList<>(list) : Collections.emptyList();
			}
			callback.onComplete(result, success);
		}
	}

	private static final class PendingSecDefOptParams {
		private final IBApiController.TrackedSecDefOptParamsCallback callback;
		private final AtomicBoolean finished = new AtomicBoolean(false);

		PendingSecDefOptParams(IBApiController.TrackedSecDefOptParamsCallback callback) {
			this.callback = callback;
		}

		void onParam(String exchange, int underlyingConId, String tradingClass,
				String multiplier, Set<String> expirations, Set<Double> strikes) {
			if (!finished.get()) {
				callback.onParam(exchange, underlyingConId, tradingClass, multiplier, expirations, strikes);
			}
		}

		void finish(boolean success) {
			if (finished.compareAndSet(false, true)) {
				callback.onEnd(success);
			}
		}
	}

	private final Object reqIdLock = new Object();
	private final ConcurrentHashMap<Integer, PendingContractDetails> contractDetailsPending = new ConcurrentHashMap<>();
	private final ConcurrentHashMap<Integer, PendingSecDefOptParams> secDefOptParamsPending = new ConcurrentHashMap<>();

	ResilientApiController(IConnectionHandler handler, ILogger inLogger, ILogger outLogger) {
		super(handler, inLogger, outLogger);
	}

	boolean isClientConnected() {
		return client() != null && client().isConnected();
	}

	int allocateReqId() {
		synchronized (reqIdLock) {
			try {
				int id = REQ_ID_FIELD.getInt(this);
				REQ_ID_FIELD.setInt(this, id + 1);
				return id;
			} catch (Exception e) {
				throw new IllegalStateException("ApiController.m_reqId", e);
			}
		}
	}

	int reqTrackedContractDetails(Contract contract, IBApiController.TrackedContractDetailsCallback callback) {
		if (!isClientConnected()) {
			return -1;
		}
		int reqId = allocateReqId();
		PendingContractDetails pending = new PendingContractDetails(callback);
		contractDetailsPending.put(reqId, pending);
		client().reqContractDetails(reqId, contract);
		sendEOM();
		return reqId;
	}

	int reqTrackedSecDefOptParams(String underlyingSymbol, String futFopExchange,
			String underlyingSecType, int underlyingConId,
			IBApiController.TrackedSecDefOptParamsCallback callback) {
		if (!isClientConnected()) {
			return -1;
		}
		int reqId = allocateReqId();
		PendingSecDefOptParams pending = new PendingSecDefOptParams(callback);
		secDefOptParamsPending.put(reqId, pending);
		client().reqSecDefOptParams(reqId, underlyingSymbol,
				futFopExchange == null ? "" : futFopExchange,
				underlyingSecType, underlyingConId);
		sendEOM();
		return reqId;
	}

	/** Test only: registers a pending contractDetails callback without a live socket. Production uses reqTrackedContractDetails. */
	void registerTrackedContractDetailsForTest(int reqId, IBApiController.TrackedContractDetailsCallback callback) {
		contractDetailsPending.put(reqId, new PendingContractDetails(callback));
	}

	/** Test only: registers a pending secDefOptParams callback without a live socket. Production uses reqTrackedSecDefOptParams. */
	void registerTrackedSecDefOptParamsForTest(int reqId, IBApiController.TrackedSecDefOptParamsCallback callback) {
		secDefOptParamsPending.put(reqId, new PendingSecDefOptParams(callback));
	}

	int pendingQueryCount() {
		return contractDetailsPending.size() + secDefOptParamsPending.size();
	}

	void failAllPendingQueries() {
		for (Integer reqId : new ArrayList<>(contractDetailsPending.keySet())) {
			PendingContractDetails pending = contractDetailsPending.remove(reqId);
			if (pending != null) {
				pending.finish(false);
			}
		}
		for (Integer reqId : new ArrayList<>(secDefOptParamsPending.keySet())) {
			PendingSecDefOptParams pending = secDefOptParamsPending.remove(reqId);
			if (pending != null) {
				pending.finish(false);
			}
		}
	}

	@Override
	public void contractDetails(int reqId, ContractDetails contractDetails) {
		PendingContractDetails pending = contractDetailsPending.get(reqId);
		if (pending != null) {
			pending.add(contractDetails);
			return;
		}
		super.contractDetails(reqId, contractDetails);
	}

	@Override
	public void bondContractDetails(int reqId, ContractDetails contractDetails) {
		PendingContractDetails pending = contractDetailsPending.get(reqId);
		if (pending != null) {
			pending.add(contractDetails);
			return;
		}
		super.bondContractDetails(reqId, contractDetails);
	}

	@Override
	public void contractDetailsEnd(int reqId) {
		PendingContractDetails pending = contractDetailsPending.remove(reqId);
		if (pending != null) {
			pending.finish(true);
			return;
		}
		super.contractDetailsEnd(reqId);
	}

	@Override
	public void securityDefinitionOptionalParameter(int reqId, String exchange, int underlyingConId,
			String tradingClass, String multiplier, Set<String> expirations, Set<Double> strikes) {
		PendingSecDefOptParams pending = secDefOptParamsPending.get(reqId);
		if (pending != null) {
			pending.onParam(exchange, underlyingConId, tradingClass, multiplier, expirations, strikes);
			return;
		}
		super.securityDefinitionOptionalParameter(reqId, exchange, underlyingConId, tradingClass, multiplier, expirations, strikes);
	}

	@Override
	public void securityDefinitionOptionalParameterEnd(int reqId) {
		PendingSecDefOptParams pending = secDefOptParamsPending.remove(reqId);
		if (pending != null) {
			pending.finish(true);
			return;
		}
		super.securityDefinitionOptionalParameterEnd(reqId);
	}

	@Override
	public void error(int id, long errorTime, int errorCode, String errorMsg, String advancedOrderRejectJson) {
		PendingContractDetails cd = contractDetailsPending.remove(id);
		if (cd != null) {
			cd.finish(false);
		}
		PendingSecDefOptParams sdp = secDefOptParamsPending.remove(id);
		if (sdp != null) {
			sdp.finish(false);
		}
		super.error(id, errorTime, errorCode, errorMsg, advancedOrderRejectJson);
	}

	@Override
	public void connectionClosed() {
		failAllPendingQueries();
		super.connectionClosed();
	}

	@Override
	public void orderStatus(int orderId, String status, Decimal filled, Decimal remaining, double avgFillPrice,
			long permId, int parentId, double lastFillPrice, int clientId, String whyHeld, double mktCapPrice) {
		if (status == null) return;
		try {
			super.orderStatus(orderId, status, filled, remaining, avgFillPrice, permId, parentId, lastFillPrice, clientId, whyHeld, mktCapPrice);
		} catch (IllegalArgumentException ex) {
			// OrderStatus.valueOf has no PreCancelled, Rejected, WarnState, or Canceled.
			RawOrderStatusListener listener = rawOrderStatusListener;
			if (listener != null)
				listener.onRawOrderStatus(orderId, status, filled, remaining, avgFillPrice, permId);
		}
	}

	@Override
	public void connect(String host, int port, int clientId, String connectOptions) {
		if (client().isConnected())
			return;
		client().setConnectOptions(connectOptions);
		client().eConnect(host, port, clientId);
		startResilientMsgThread();
		sendEOM();
	}

	private void startResilientMsgThread() {
		final EReaderSignal signal = new EJavaSignal();
		final EReader reader = new EReader(client(), signal);
		reader.start();
		new Thread(() -> {
			while (client().isConnected()) {
				signal.waitForSignal();
				InboundMsgLoop.drain(client()::isConnected, reader::processMsgs, this::error);
			}
		}, "IB-Msg-Processor").start();
	}
}
