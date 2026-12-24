package com.avalok.ib.rm;

import java.math.BigDecimal;

import com.ib.client.Contract;
import com.ib.client.Types.Right;

/** Risk pair and position key. Does not use IBContract.pair(). */
public final class RmPair {
	private RmPair() {}

	public static String secType(Contract c) {
		if (c == null) return null;
		String s = c.getSecType();
		if (s == null || s.isEmpty() || "None".equals(s)) return null;
		return s;
	}

	/** Non-empty and not SMART. */
	public static String usableExchange(String v) {
		if (v == null) return null;
		String t = v.trim();
		if (t.isEmpty() || "SMART".equals(t)) return null;
		return t;
	}

	/** Only an 8-digit lastTradeDate. Do not fall back to the contract month. */
	public static String ymd(String lastTradeDate) {
		if (lastTradeDate != null && lastTradeDate.matches("\\d{8}")) return lastTradeDate;
		return null;
	}

	/**
	 * 8-digit last trade date for a contract. updatePortfolio and openOrder only
	 * populate lastTradeDateOrContractMonth; 6-digit contract months remain rejected.
	 */
	public static String contractYmd(Contract c) {
		if (c == null) return null;
		String date = ymd(c.lastTradeDate());
		if (date != null) return date;
		return ymd(leadingDateToken(c.lastTradeDateOrContractMonth()));
	}

	private static String leadingDateToken(String raw) {
		if (raw == null) return null;
		String t = raw.trim();
		if (t.isEmpty()) return null;
		int end = 0;
		while (end < t.length()) {
			char ch = t.charAt(end);
			if (ch == '-' || Character.isWhitespace(ch)) break;
			end++;
		}
		return t.substring(0, end);
	}

	public static String pair(Contract c) {
		String sec = secType(c);
		if (sec == null || c == null) return null;
		switch (sec) {
		case "STK":
		case "CASH":
			if (empty(c.currency()) || empty(c.symbol())) return null;
			return c.currency() + "-" + c.symbol();
		case "FUT": {
			String date = contractYmd(c);
			String mult = multiplierToken(c.multiplier());
			if (date == null || mult == null || empty(c.currency()) || empty(c.symbol())) return null;
			return c.currency() + "-" + c.symbol() + "@" + date + "@" + mult;
		}
		case "OPT":
		case "FOP": {
			String date = contractYmd(c);
			String mult = multiplierToken(c.multiplier());
			String right = rightCode(c.right());
			String strike = strikeToken(c.strike());
			if (date == null || mult == null || right == null || strike == null || c.conid() == 0
					|| empty(c.currency()) || empty(c.symbol())) return null;
			return c.currency() + "-" + c.symbol() + "@" + date + "@" + mult + right + strike + "@" + c.conid();
		}
		case "BOND":
			if (empty(c.tradingClass()) || c.conid() == 0) return null;
			return c.tradingClass() + "-" + c.conid();
		default:
			return null;
		}
	}

	public static String positionKey(Contract c) {
		String sec = secType(c);
		if (sec == null || "BAG".equals(sec)) return null;
		String pair = pair(c);
		String primary = usableExchange(c.primaryExch());
		String exch = usableExchange(c.exchange());
		int conId = c.conid();
		if (pair != null) {
			if (primary != null) return primary + ":" + sec + ":" + pair;
			if (exch != null) return exch + ":" + sec + ":" + pair;
			if (conId != 0) return sec + ":conid:" + conId;
			return null;
		}
		if (conId == 0) return null;
		String exchange = primary != null ? primary : exch;
		if (exchange != null) return exchange + ":" + sec + ":conid:" + conId;
		return sec + ":conid:" + conId;
	}

	/** Order exchange: primary listing. Futures with no primary use the contract exchange. */
	public static String orderExchange(Contract c) {
		String primary = usableExchange(c == null ? null : c.primaryExch());
		if (primary != null) return primary;
		if ("FUT".equals(secType(c))) return usableExchange(c.exchange());
		return null;
	}

	public static Object multiplierNumber(Contract c) {
		String token = multiplierToken(c == null ? null : c.multiplier());
		if (token == null) return "STK".equals(secType(c)) ? BigDecimal.ONE : null;
		return new BigDecimal(token);
	}

	public static String multiplierToken(String raw) {
		if (raw == null || raw.trim().isEmpty()) return null;
		try {
			return new BigDecimal(raw.trim()).stripTrailingZeros().toPlainString();
		} catch (NumberFormatException e) {
			return null;
		}
	}

	// Keep at least one decimal place (150 -> "150.0") without rounding away finer decimals (100.25 -> "100.25").
	public static String strikeToken(double strike) {
		if (!Double.isFinite(strike)) return null;
		BigDecimal bd = BigDecimal.valueOf(strike).stripTrailingZeros();
		if (bd.scale() < 1) bd = bd.setScale(1);
		return bd.toPlainString();
	}

	public static boolean usablePrice(double v) {
		return Double.isFinite(v) && v != 0d && v != Double.MAX_VALUE;
	}

	private static String rightCode(Right right) {
		if (right == Right.Call) return "C";
		if (right == Right.Put) return "P";
		return null;
	}

	private static boolean empty(String s) {
		return s == null || s.isEmpty();
	}
}
