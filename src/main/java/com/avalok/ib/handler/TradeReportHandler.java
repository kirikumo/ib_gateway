package com.avalok.ib.handler;

import com.alibaba.fastjson.JSONObject;
import com.bitex.util.Redis;
import com.ib.client.CommissionAndFeesReport;
import com.ib.client.Contract;
import com.ib.client.Execution;
import com.ib.controller.ApiController;
import redis.clients.jedis.Jedis;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import static com.bitex.util.DebugUtil.err;
import static com.bitex.util.DebugUtil.log;

public class TradeReportHandler implements ApiController.ITradeReportHandler {
    /** Test only. Production leaves this unset and writes to Redis. */
    @FunctionalInterface
    interface TradeWriter {
        void write(String key, String tradeKey, String json);
    }

    private final ConcurrentHashMap<String, JSONObject> result = new ConcurrentHashMap<>();
    private static final int MAX_TRADE_RESULT_SIZE = 10000;
    private final Function<Execution, String> orderRefResolver;
    private final TradeWriter writer;

    public TradeReportHandler() {
        this(Execution::orderRef, null);
    }

    public TradeReportHandler(Function<Execution, String> orderRefResolver) {
        this(orderRefResolver, null);
    }

    /** Test only. Production uses {@link #TradeReportHandler(Function)}, which writes Redis. */
    TradeReportHandler(Function<Execution, String> orderRefResolver, TradeWriter writer) {
        this.orderRefResolver = orderRefResolver != null ? orderRefResolver : Execution::orderRef;
        this.writer = writer;
    }

    @Override
    public void tradeReport(String tradeKey, Contract contract, Execution execution) {
		if (result.size() >= MAX_TRADE_RESULT_SIZE) {
			err("Trade result map exceeded max size: " + MAX_TRADE_RESULT_SIZE);
			int toRemove = MAX_TRADE_RESULT_SIZE / 2;
			result.entrySet().stream()
				.limit(toRemove)
				.map(Map.Entry::getKey)
				.forEach(result::remove);
        }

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
        j.put("orderRef", orderRefResolver.apply(execution));
        j.put("evRule", execution.evRule());
        j.put("evMultiplier", execution.evMultiplier());
        j.put("modelCode", execution.modelCode());
        j.put("lastLiquidity", execution.lastLiquidityStr());
        persistTrade(tradeKey, j);
    }

    @Override
    public void tradeReportEnd() {
        flushTrades();
        log("tradeReportEnd");
    }

    @Override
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
        persistTrade(tradeKey, j);
    }

    private void persistTrade(String tradeKey, JSONObject j) {
        String acctNumber = j.getString("acctNumber");
        if (acctNumber == null) return;
        j.put("tradeKey", tradeKey);
        String key = "TradeReport:" + acctNumber;
        String json = j.toJSONString();
        if (writer != null) writer.write(key, tradeKey, json);
        else Redis.exec(t -> t.hset(key, tradeKey, json));
    }

    private void flushTrades() {
        if (writer != null) {
            result.forEach((tradeKey, v) -> {
                String acctNumber = v.getString("acctNumber");
                if (acctNumber == null) return;
                v.put("tradeKey", tradeKey);
                writer.write("TradeReport:" + acctNumber, tradeKey, v.toJSONString());
            });
            return;
        }
        Redis.exec(t -> {
            result.forEach((tradeKey, v) -> {
                String acctNumber = v.getString("acctNumber");
                if (acctNumber == null) return;
                v.put("tradeKey", tradeKey);
                t.hset("TradeReport:" + acctNumber, tradeKey, v.toJSONString());
            });
        });
    }
}
