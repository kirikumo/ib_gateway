# Design

## Context

問題背景與下游對齊共識見 [proposal.md](proposal.md)。既有程式與約束如下：
- **禁止修改 `src/main/java/com/ib/`**：`EDecoderUtils.java` 將 Protobuf `double` 乘數轉成 `"100.0"` 的行為不可直接修改官方程式碼，須於 `com.avalok.ib.IBContract` 層統一處理。
- **既有建構入口**：`IBContract` 繼承自 `com.ib.client.Contract`，其所有建構與複製路徑（`IBContract(Contract)`、`IBContract(JSONObject)`、`IBContract(String, String)`、`copyFrom(IBContract)`）皆呼叫 `multiplier(String)` 後再執行 `buildFullInfo()`。
- **Java 14 / JUnit 4 / 不載入 `Redis`**：維持 Java 14 語法與既有縮排（tabs）。

## Goals / Non-Goals

**Goals:**
- 在 `IBContract` 單一入口統一完成 `multiplier` 去尾零正規化，使所有衍生輸出（`pair()`、`shownName()`、`toJSON()`、Redis 鍵名、`equals()`、`hashCode()`、`matchFullDetails()`）與 `RmPair` 的乘數格式一致。
- 對下游仍帶 `"100.0"` 的舊請求保持入口相容（進入 `IBContract` 即轉為 `"100"`）。
- 在 `RmPair` 將選擇權 `strike` 格式化改為至少一位小數且保留有效小數位（如 `150.0`、`150.5`、`100.25`），消除 `%.1f` 對 `.25`/`.75` 行權價的四捨五入失真，與 `IBContract.pair()` 完全對齊。

**Non-Goals:**
- 不修改 `src/main/java/com/ib/` 官方 API 程式碼。
- 不改變 `IBContract` 既有的 `FUT` 乘數為 `1` 省略 `@1` 規則，也不改變 `RmPair` `FUT` 保留 `@1` 的既有規格（下游已確認自行於風控比對端相容 `FUT @1`）。

## Decisions

### 1. 覆寫 `IBContract.multiplier(String)` 執行去尾零正規化

**決策**：
- 在 `IBContract` 新增 `public static String normalizeMultiplier(String raw)` 並覆寫 `@Override public void multiplier(String v)`：
  ```java
  @Override
  public void multiplier(String v) {
      super.multiplier(normalizeMultiplier(v));
  }

  public static String normalizeMultiplier(String raw) {
      if (raw == null) return null;
      String t = raw.trim();
      if (t.isEmpty()) return t;
      try {
          return new BigDecimal(t).stripTrailingZeros().toPlainString();
      } catch (NumberFormatException e) {
          return t;
      }
  }
  ```
- 理由：
  - 使用 `BigDecimal.stripTrailingZeros().toPlainString()` 與 `RmPair.multiplierToken()` 完全同源，且 `.toPlainString()` 避免 Java `BigDecimal.stripTrailingZeros().toString()` 將 `100.0` 轉成 `"1E+2"` 的陷阱。
  - 覆寫 `multiplier(String)` 可一次涵蓋所有建構子、JSON 解析、字串解析、複製與外部 setter 呼叫，不需要在 `pair()`、`toJSON()`、`equals()`、`matchFullDetails()` 多處重複正規化。
  - 送往 TWS 時，`EClientUtils` 執行 `Double.parseDouble("100")`、`EClient` 送出 `"100"`，與 IB 協議完全相容；`TopMktDataHandler` / `DeepMktDataHandler` 的 `Double.parseDouble(contract.multiplier())` 亦完全相容。

**替代方案考量**：
- *方案 B：僅在 `IBContract.buildFullInfo()` 拼 `pair()` 時正規化，保留 `multiplier()` 原值 `"100.0"`。*
  - 捨棄原因：`toJSON()` 仍會輸出 `"multiplier": "100.0"`，下游用 `FIND_CONTRACTS_TO_REDIS` 拿到的 `multiplier` 拼 key 會與 `pair()` 互相矛盾，且 `equals()`／`matchFullDetails()` 仍會出現 `"100"` vs `"100.0"` 不相等。
- *方案 C：直接修改 `src/main/java/com/ib/client/EDecoderUtils.java`。*
  - 捨棄原因：違反 `AGENTS.md` 禁止修改 `src/main/java/com/ib/` 規範，且無法處理下游 JSON 傳入 `"100.0"` 的情況。

### 2. `RmPair` 選擇權 `strike` 改為至少一位小數、保留有效小數位

**決策**：
- 在 `RmPair` 新增 `public static String strikeToken(double strike)` 取代 `String.format(Locale.US, "%.1f", c.strike())`：
  ```java
  public static String strikeToken(double strike) {
      if (!Double.isFinite(strike)) return null;
      BigDecimal bd = BigDecimal.valueOf(strike).stripTrailingZeros();
      if (bd.scale() < 1) bd = bd.setScale(1);
      return bd.toPlainString();
  }
  ```
- 理由：
  - `150.0` → `"150.0"`、`7280.0` → `"7280.0"`、`150.5` → `"150.5"`，對既有 `.0`／`.5` 行權價完全零變動。
  - `100.25` → `"100.25"`、`0.125` → `"0.125"`，不再被 `%.1f` 四捨五入失真，且與 `IBContract.pair()` 完全對齊，同時避免大數值產生科學記號。
  - 同步更新 `doc/ibkr_risk_feed.md` 與 `rm-ibkr-risk-feed` 規格說明。

## Risks / Trade-offs

- **[風險] Breaking Change：現有執行中的策略若仍在訂閱 `@100.0` 頻道，熱重啟 Gateway 將導致頻道名切換為 `@100` 而漏收行情** → 緩解：依與下游約定於盤前同步部署重啟 Gateway 與下游策略，並清理 Redis 殘留的舊 `IBGateway:Contract:*` 快取鍵。
- **[風險] `BigDecimal("0.0").stripTrailingZeros().toPlainString()` 在舊 JDK 8 有不去掉小數點的歷史 bug** → 緩解：本專案以 Java 17+ 執行，且 Java 8u+ 已修復該問題；可透過編譯與測試驗證。

## Migration Plan

1. 下游先備妥乘數去尾零與 `FUT @1` 相容修改。
2. 盤前部署並重啟新版 Gateway，同時清理 Redis 中舊的 `IBGateway:Contract:*`（含 `@100.0`、`@50.0` 等）快取鍵與過期訂閱旗標。
3. 下游同步部署並重啟風控、策略執行器與後端服務，透過 `FIND_CONTRACTS_TO_REDIS` 重拉合約並以新 `pair` 訂閱。
4. 若需回退，只需回退 Gateway commit、清快取並重啟即可。
