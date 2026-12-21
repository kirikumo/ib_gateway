package com.avalok.ib.handler;

import static com.bitex.util.DebugUtil.err;
import static com.bitex.util.DebugUtil.info;
import static com.bitex.util.DebugUtil.log;
import static com.bitex.util.DebugUtil.warn;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.avalok.ib.IBContract;
import com.bitex.util.Redis;
import com.ib.client.Decimal;
import com.ib.client.TickAttrib;
import com.ib.client.TickType;
import com.ib.controller.ApiController.ITopMktDataHandler;

import redis.clients.jedis.Jedis;

/**
 * Reuse the broadcast and internal cache structure from DeepMktDataHandler
 */
public class TopMktDataHandler implements ITopMktDataHandler{
	public enum MarketRegion {
		US,
		CA,
		HK_APAC,
		JP,
		AU,
		EU,
		UNKNOWN
	}

	static final long TOP_COALESCE_MS = 5L;
	static final ScheduledExecutorService TOP_FLUSH_EXECUTOR = Executors.newSingleThreadScheduledExecutor(r -> {
		Thread t = new Thread(r, "MktDataTopFlush");
		t.setDaemon(true);
		return t;
	});

	protected boolean _debug = false;
	public final int max_depth = 1;
	protected IBContract _contract;
	public final double multiplier;
	protected final double marketDataSizeMultiplier;
	protected final String publishODBKChannel; // Publish odbk to universal system
	protected final String publishTickChannel; // Publish odbk to universal system
	protected final String setexTickChannel;
	protected final String streamODBKChannel;

	protected final JSONArray topDataSnapshot = new JSONArray();
	protected final JSONObject[] topAsks = new JSONObject[] {new JSONObject()};
	protected final JSONObject[] topBids = new JSONObject[] {new JSONObject()};
	protected boolean topDataInited = false; // Wait until all ASK/BID filled

	protected final JSONArray newTicksData = new JSONArray();
	protected final JSONArray newTicks = new JSONArray();
	protected final JSONArray cacheTicksData = new JSONArray();
	protected final JSONArray cacheTicks = new JSONArray();
	// Wait until tickSnapshotEnd(), This function suddenly does not work any more. 20200514
	// protected boolean tickDataInited = false;
	protected boolean tickDataInited = true;
	protected String cacheKey = "Unknown";
	private Integer nowMarketDataType = null;
	private final long subscribedAtMs;
	private final MarketRegion marketRegion;
	private final Object topLock = new Object();
	private final boolean broadcastTopEnabled;
	private boolean bidDirty = false;
	private boolean askDirty = false;
	private boolean closed = false;
	private long flushGen = 0L;
	private ScheduledFuture<?> pendingFlush = null;

	private Consumer<Jedis> broadcastTickLambda;
	private Consumer<Jedis> cacheTickLambda;
	public TopMktDataHandler(IBContract contract, String gwName, double sizeMultiplier, boolean broadcastTop, boolean broadcastTick) {
		this(contract, gwName, sizeMultiplier, broadcastTop, broadcastTick, MarketRegion.UNKNOWN);
	}

	public TopMktDataHandler(IBContract contract, String gwName, double sizeMultiplier, boolean broadcastTop, boolean broadcastTick, MarketRegion marketRegion) {
		subscribedAtMs = System.currentTimeMillis();
		this.marketRegion = marketRegion == null ? MarketRegion.UNKNOWN : marketRegion;
		broadcastTopEnabled = broadcastTop;
		_contract = contract;
		publishODBKChannel = "URANUS:"+contract.exchange()+":"+contract.pair()+":"+gwName+":full_odbk_channel";
		publishTickChannel = "URANUS:"+contract.exchange()+":"+contract.pair()+":"+gwName+":full_tick_channel";
		setexTickChannel = "URANUS:"+contract.exchange()+":"+contract.pair()+":"+gwName+":tick:expire";
		streamODBKChannel = "URANUS:"+contract.exchange()+":"+contract.pair()+":"+gwName+":tick:stream";
//		publishODBKChannel = "URANUS:"+contract.pair()+":full_odbk_channel";
//		publishTickChannel = "URANUS:"+contract.pair()+":full_tick_channel";
		marketDataSizeMultiplier = sizeMultiplier;

		if (contract.multiplier() == null)
			multiplier = 1;
		else
			multiplier = Double.parseDouble(contract.multiplier());
//		Long t0 = System.currentTimeMillis();
//		new Thread(() -> {
//            try {
//                while (true) {
//					JSONObject contractDetail = ContractDetailsHandler.findDetails(contract);
//					if (contractDetail != null) {
//						marketDataSizeMultiplier = contractDetail.getIntValue("suggestedSizeIncrement");
//						break;
//					}
//					log("wait for contract details " + publishODBKChannel);
//                    Thread.sleep(1000);
//                }
//            } catch (InterruptedException e) {
//                e.printStackTrace();
//            }
//        }).start();

		// while (true) {
		// 	JSONObject contractDetail = ContractDetailsHandler.findDetails(contract);
		// 	if (contractDetail != null) {
		// 		marketDataSizeMultiplier = contractDetail.getIntValue("suggestedSizeIncrement");
		// 		break;
		// 	}

		// 	if (t0 < System.currentTimeMillis() - 2000) {
		// 		Contract c = contract;
		// 		c.exchange("SMART");
		// 		IBContract smartIbc = new IBContract(c);
		// 		JSONObject smartContractDetail = ContractDetailsHandler.findDetails(smartIbc);
		// 		if (smartContractDetail != null) {
		// 			info("WARNING!! FIX _contract.exchange FROM"+ _contract.exchange() + " to SMART");
		// 			_contract = smartIbc;
		// 			marketDataSizeMultiplier = smartContractDetail.getIntValue("suggestedSizeIncrement");
		// 			break;
		// 		}
		// 	}
		// 	log("wait for contract details " + publishODBKChannel);
		// 	sleep(1000);
		// }
		// Pre-build snapshot
		topDataSnapshot.add(topBids);
		topDataSnapshot.add(topAsks);
		topDataSnapshot.add(0); // Timestamp
		topDataSnapshot.add(null); // data delay ms

		// Pre-build tick data.
		newTicks.add(new JSONObject());
		newTicksData.add(newTicks);
		newTicksData.add(0); // Timestamp
		newTicksData.add(null); // data delay ms

		cacheTicks.add(new JSONObject());
		cacheTicksData.add(cacheTicks);
		cacheTicksData.add(0); // Timestamp
		cacheTicksData.add(null); // data delay ms
		// Pre-build broadcast lambda.
		if (broadcastTop) {
			broadcastTickLambda = new Consumer<Jedis>() {
				@Override
				public void accept(Jedis t) {
					if (_debug)
						warn("Publish to " + publishTickChannel);
					t.publish(publishTickChannel, JSON.toJSONString(newTicksData));
//					t.setex(setexTickChannel,300, JSON.toJSONString(newTicksData));
				}
			};

			cacheTickLambda = new Consumer<Jedis>() {
				@Override
				public void accept(Jedis t) {
					if (_debug)
						warn("Setex to " + setexTickChannel);
					t.setex(setexTickChannel,86400, JSON.toJSONString(cacheTicksData));
				}
			};
		}
	}

	public IBContract contract() { return _contract; }

	public long subscribedAtMs() {
		return subscribedAtMs;
	}

	public MarketRegion marketRegion() {
		return marketRegion;
	}

	Double bidPrice, askPrice; // To determine last trade side
	@Override
	public void tickPrice(TickType tickType, double price, TickAttrib attribs) {
		if (_debug)
			info(_contract.shownName() + " tickPrice() tickType " + tickType + " price " + price + " attribs " + attribs);
		// Do not switch on the enum. javac's synthetic $SwitchMap class kills the IB inbound thread if the class file is missing.
		if (tickType == TickType.BID || tickType == TickType.DELAYED_BID) {
			synchronized (topLock) {
				bidPrice = price;
				topBids[0].put("p", price);
			}
		} else if (tickType == TickType.ASK || tickType == TickType.DELAYED_ASK) {
			synchronized (topLock) {
				askPrice = price;
				topAsks[0].put("p", price);
			}
		} else if (tickType == TickType.LAST || tickType == TickType.DELAYED_LAST) {
			lastTickPrice = price;
		} else if (tickType == TickType.CLOSE || tickType == TickType.DELAYED_CLOSE) {
			close = price;
		} else if (tickType == TickType.LOW || tickType == TickType.DELAYED_LOW) {
			if (price > 0) dayLow = price;
		} else if (tickType == TickType.HIGH || tickType == TickType.DELAYED_HIGH) {
			if (price > 0) dayHigh = price;
		} else if (tickType == TickType.OPEN || tickType == TickType.DELAYED_OPEN
				|| tickType == TickType.HALTED || tickType == TickType.DELAYED_HALTED
				|| tickType == TickType.BID_YIELD || tickType == TickType.ASK_YIELD
				|| tickType == TickType.LAST_YIELD) {
			// ignore
		} else {
			info(_contract.shownName() + " tickPrice() tickType " + tickType + " price " + price + " attribs " + attribs);
		}
	}

	@Override
	public void tickSize(TickType tickType, Decimal size_in_lot) {
		Double size;
		if (_contract.exchange().equals("SEHK") || _contract.exchange().equals("HKFE")){
			size = size_in_lot.longValue() * 1.0;
		} else {
//			log("size_in_lot: " + size_in_lot.longValue() + " multiplier: "+ multiplier + " marketDataSizeMultiplier: "+ marketDataSizeMultiplier);
			size = size_in_lot.longValue() * multiplier * marketDataSizeMultiplier;
			if (size == 0) {
				size = size_in_lot.longValue() * multiplier;
			}
		}
		if (_debug)
			info(_contract.shownName() + " tickSize() tickType " + tickType + " size " + size);
		if (tickType == TickType.BID_SIZE || tickType == TickType.DELAYED_BID_SIZE) {
			String payload = null;
			synchronized (topLock) {
				topBids[0].put("s", size);
				if (topBids[0].getDouble("p") != null && tickDataInited)
					payload = onTopSideUpdatedLocked(true);
			}
			if (payload != null)
				publishTopPayload(payload, false);
		} else if (tickType == TickType.ASK_SIZE || tickType == TickType.DELAYED_ASK_SIZE) {
			String payload = null;
			synchronized (topLock) {
				topAsks[0].put("s", size);
				if (topAsks[0].getDouble("p") != null && tickDataInited)
					payload = onTopSideUpdatedLocked(false);
			}
			if (payload != null)
				publishTopPayload(payload, false);
		} else if (tickType == TickType.LAST_SIZE || tickType == TickType.DELAYED_LAST_SIZE) {
			lastTickSize = size;
		} else if (tickType == TickType.VOLUME || tickType == TickType.DELAYED_VOLUME) {
			lastTickVolume = size;
			recordLastTrade();
		} else if (tickType == TickType.OPEN || tickType == TickType.CLOSE
				|| tickType == TickType.HALTED || tickType == TickType.DELAYED_HALTED) {
			// ignore
		} else {
			info(_contract.shownName() + " tickSize() tickType " + tickType + " size " + size);
		}
	}

	/////////////////////////////////////////////////////
	// Trade tick always comes with triple(or more) messages:
	// tickString() tickType LAST_TIMESTAMP VALUE: 1620015539
	// tickPrice() tickType LAST price 58280.0
	// tickSize() tickType LAST_SIZE size 1
	// tickSize() tickType LAST_SIZE size 2 (same price, multiple trades)
	// tickPrice() tickType LAST price 59120.0 (if have more trade at same time)
	// tickSize() tickType LAST_SIZE size 1 (if have more trade at same time)
	/////////////////////////////////////////////////////
	private Long lastTickTime = 0l;
	public Double lastTickPrice = null;
	private Double lastTickSize = null;
	private Double lastTickVolume = 0.0;
	private JSONObject lastTrade;
	private JSONObject cacheTrade;
	private Long delayMs = null;
	public Double close = null;
	public Double dayHigh = null;
	public Double dayLow = null;

	private void recordLastTrade() {
		if (tickDataInited == false) return;
		if (lastTickSize == null || lastTickSize == 0) return;
		if (lastTickPrice == null || lastTickPrice <= 0 || lastTickSize == null || lastTickSize < 0) {
			err(_contract.shownName() + " Call recordLastTrade() with incompleted data " + _contract.shownName() + " lastTickPrice "
					+ lastTickPrice + " lastTickSize " + lastTickSize);
			return;
		}
		lastTrade = new JSONObject();
		// Guess last trade side by price difference.
		if (bidPrice != null && askPrice != null) {
			if (Math.abs(bidPrice-lastTickPrice) < Math.abs(askPrice-lastTickPrice))
				lastTrade.put("T", "SELL");
			else
				lastTrade.put("T", "BUY");
		} else
			lastTrade.put("T", "BUY");
		lastTrade.put("p", lastTickPrice);
		lastTrade.put("s", lastTickSize);
		lastTrade.put("v", lastTickVolume);
		lastTrade.put("closePrice", close);
		lastTrade.put("t", lastTickTime);
		newTicks.set(0, lastTrade);
		newTicksData.set(1, System.currentTimeMillis());
		newTicksData.set(2, delayMs);
		if (broadcastTickLambda != null)
			Redis.exec(broadcastTickLambda);
		cacheLastTrade();
	}

	private void cacheLastTrade() {
		if (tickDataInited == false) return;

		double lastPrice;
		double lastSize;
		if (lastTickPrice == null || lastTickPrice <= 0 )
			lastPrice = 0.0;
		else lastPrice = lastTickPrice;

		if (lastTickSize == null || lastTickSize <= 0)
			lastSize = 0.0;
		else lastSize = lastTickSize;

		cacheTrade = new JSONObject();
		// Guess last trade side by price difference.
		if (bidPrice != null && askPrice != null) {
			if (Math.abs(bidPrice-lastPrice) < Math.abs(askPrice-lastPrice))
				cacheTrade.put("T", "SELL");
			else
				cacheTrade.put("T", "BUY");
		} else
			cacheTrade.put("T", "BUY");

		cacheTrade.put("p", lastPrice);
		cacheTrade.put("s", lastSize);
		cacheTrade.put("v", lastTickVolume);
		cacheTrade.put("closePrice", close);
		cacheTrade.put("dayHigh", dayHigh);
		cacheTrade.put("dayLow", dayLow);
		cacheTrade.put("t", lastTickTime);
		cacheTicks.set(0, cacheTrade);
		cacheTicksData.set(1, System.currentTimeMillis());
		cacheTicksData.set(2, delayMs);

		if (cacheTickLambda != null)
			Redis.exec(cacheTickLambda);
	}

	@Override
	public void tickString(TickType tickType, String value) {
		if (_debug)
			info(_contract.shownName() + " tickString() tickType " + tickType + " VALUE: " + value);
		if (tickType == TickType.LAST_TIMESTAMP) {
			lastTickTime = Long.parseLong(value) * 1000;
			synchronized (topLock) {
				if (delayMs == null || delayMs != 0L)
					delayMs = 0L;
			}
			if (lastTickSize != null)
				recordLastTrade();
			lastTickSize = null;
		} else if (tickType == TickType.DELAYED_LAST_TIMESTAMP) {
			lastTickTime = Long.parseLong(value) * 1000;
			long exchangeTimeMs = Long.parseLong(value) * 1000L;
			long currentTimeMs = System.currentTimeMillis();
			long tmpDelayMs = ((currentTimeMs - exchangeTimeMs) / 60000) * 60000;
			synchronized (topLock) {
				if (delayMs == null || tmpDelayMs < delayMs)
					delayMs = tmpDelayMs;
			}
			if (lastTickSize != null)
				recordLastTrade();
			lastTickSize = null;
		} else {
			info(_contract.shownName() + " tickString() tickType " + tickType + " VALUE: " + value);
		}
	}

	@Override
	public void tickSnapshotEnd() {
		// This function suddenly does not work. 20200514
		String payload = null;
		synchronized (topLock) {
			tickDataInited = true;
			if (!closed && broadcastTopEnabled && hasTopPrice()) {
				if (pendingFlush != null) {
					pendingFlush.cancel(false);
					pendingFlush = null;
				}
				flushGen++;
				payload = snapshotTopPayloadLocked();
			}
		}
		if (payload != null)
			publishTopPayload(payload, true);
	}

	private boolean hasTopPrice() {
		return topBids[0].getDouble("p") != null || topAsks[0].getDouble("p") != null;
	}

	private String onTopSideUpdatedLocked(boolean isBid) {
		if (!broadcastTopEnabled || closed)
			return null;
		if (isBid)
			bidDirty = true;
		else
			askDirty = true;
		// Flush immediately once both sides arrive in the same window.
		if (bidDirty && askDirty) {
			if (pendingFlush != null) {
				pendingFlush.cancel(false);
				pendingFlush = null;
			}
			flushGen++;
			return snapshotTopPayloadLocked();
		}
		// Leading-edge fixed cap: do not push back an already-scheduled flush.
		if (pendingFlush == null) {
			final long gen = ++flushGen;
			pendingFlush = TOP_FLUSH_EXECUTOR.schedule(() -> flushPendingTop(gen), TOP_COALESCE_MS, TimeUnit.MILLISECONDS);
		}
		return null;
	}

	private void flushPendingTop(long gen) {
		String payload;
		synchronized (topLock) {
			if (closed || gen != flushGen || !broadcastTopEnabled || (!bidDirty && !askDirty))
				return;
			pendingFlush = null;
			payload = snapshotTopPayloadLocked();
		}
		publishTopPayload(payload, false);
	}

	private String snapshotTopPayloadLocked() {
		bidDirty = false;
		askDirty = false;
		topDataSnapshot.set(2, System.currentTimeMillis());
		topDataSnapshot.set(3, delayMs);
		return JSON.toJSONString(topDataSnapshot);
	}

	private void publishTopPayload(String payload, boolean verbose) {
		if (!broadcastTopEnabled || payload == null)
			return;
		Redis.exec(new Consumer<Jedis>() {
			@Override
			public void accept(Jedis t) {
				// Dont do this when same depth handler is working.
				Long depthT = DeepMktDataHandler.CHANNEL_TIME.get(publishODBKChannel);
				if (depthT == null || depthT < System.currentTimeMillis() - 1000) {
					if (_debug)
						warn("Publish to " + publishODBKChannel);
					t.publish(publishODBKChannel, payload);
				} else if (_debug)
					warn("Dont publish to " + publishODBKChannel);
			}
		});
		if (verbose)
			log(">>> broadcast top " + publishODBKChannel);
	}

	public void close() {
		synchronized (topLock) {
			closed = true;
			bidDirty = false;
			askDirty = false;
			flushGen++;
			if (pendingFlush != null) {
				pendingFlush.cancel(false);
				pendingFlush = null;
			}
		}
	}

	@Override
	public void marketDataType(int marketDataType) {
		// https://interactivebrokers.github.io/tws-api/market_data_type.html
		// Switch to live (1) frozen (2) delayed (3) or delayed frozen (4)
		synchronized (topLock) {
			if (marketDataType == 1) {
				info(_contract.shownName() + " marketDataType() " + marketDataType);
				delayMs = 0L;
			} else {
				warn(_contract.shownName() + " marketDataType() " + marketDataType);
				if (nowMarketDataType == null || nowMarketDataType != marketDataType) {
					delayMs = null;
				}
			}
			nowMarketDataType = marketDataType;
		}
		Redis.setex(cacheKey, 86400, String.valueOf(marketDataType));
	}

	public void setMktCacheKey(String key) {
		cacheKey = key;
	}

	@Override
	public void tickReqParams(int tickerId, double minTick, String bboExchange, int snapshotPermissions) {
		info(_contract.shownName() + " tickReqParams() tickerId " + tickerId + " minTick " + minTick + " bboExchange " + bboExchange + " snapshotPermissions " + snapshotPermissions);
	}

	@Override
	public void tickReqParamsProtoBuf(com.ib.client.protobuf.TickReqParamsProto.TickReqParams tickReqParamsProto) {
	}

	public double getSizeMultiplier() {
		return marketDataSizeMultiplier;
	}

}
