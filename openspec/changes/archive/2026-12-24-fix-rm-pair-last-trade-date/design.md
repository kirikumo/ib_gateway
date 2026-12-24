# Design

## Context

問題背景與實測證據見 [proposal.md](proposal.md)。既有程式與約束如下：
- **禁止修改 `src/main/java/com/ib/`**：IB API 的 `updatePortfolio`（文字與 Protobuf 協議）均僅寫入 `Contract.lastTradeDateOrContractMonth` 而不寫入 `Contract.lastTradeDate`（僅 `reqContractDetails` 額外寫入 `lastTradeDate`）。
- **既有規格與測試**：[RmOrderBuilderTest.java](../../../src/test/java/com/avalok/ib/rm/RmOrderBuilderTest.java) 明確測試 6 碼合約月 `"202607"` 必須回傳 `pair = null`，不得將 6 碼合約月誤當 8 碼最後交易日，也不得使用 `ContractDetails.realExpirationDate`。
- **既有架構**：`RmPair.pair(Contract)` 同時被 `RmAccountFeed`（`balance`）與 `RmOrderBuilder`（`order`／`open`）共用。

## Goals / Non-Goals

**Goals:**
- 修正 `RmAccountFeed` 寫入 `RM:IBKR:{account}:balance` 時，所有 `OPT`／`FOP`／`FUT` 持倉 `pair` 恆為 `null` 且 key 退回 `:conid:` 的缺陷。
- 維持嚴格 8 碼 `yyyyMMdd` 驗證，不把 6 碼合約月（如 `"202607"`）當作最後交易日。
- 讓 `RmOrderFeed` 在收到帶 8 碼 `lastTradeDateOrContractMonth` 的 `openOrder` 時也能即時組出正確 `pair`，並於 `applyDetails` 同步保留。

**Non-Goals:**
- 不修改 `src/main/java/com/ib/` 官方程式碼。
- 不使用 `ContractDetails.realExpirationDate`。
- 不改變 `RmAccountFeed` 既有 30 秒輪詢或 `AccountReady=false`／`NetLiquidation` 寫入條件。

## Decisions

### 1. 在 `RmPair` 新增 `contractYmd(Contract)` 作為統一日期解析入口

**決策**：
- 在 `RmPair` 新增 `public static String contractYmd(Contract c)` 並於 `pair(Contract)` 的 `FUT`、`OPT`、`FOP` 分支改用 `contractYmd(c)`：
  ```java
  public static String contractYmd(Contract c) {
      if (c == null) return null;
      String d = ymd(c.lastTradeDate());
      if (d != null) return d;
      return ymd(leadingDateToken(c.lastTradeDateOrContractMonth()));
  }

  private static String leadingDateToken(String raw) {
      if (raw == null) return null;
      String t = raw.trim();
      if (t.isEmpty()) return null;
      for (int i = 0; i < t.length(); i++) {
          char ch = t.charAt(i);
          if (ch == '-' || Character.isWhitespace(ch))
              return t.substring(0, i);
      }
      return t;
  }
  ```
- 並在 `RmOrderFeed.applyDetails(Contract dest, Contract src)` 中將：
  ```java
  if (RmPair.ymd(src.lastTradeDate()) != null) dest.lastTradeDate(src.lastTradeDate());
  ```
  擴展為：
  ```java
  String ymd = RmPair.contractYmd(src);
  if (ymd != null && (RmPair.ymd(src.lastTradeDate()) != null || RmPair.ymd(dest.lastTradeDate()) == null))
      dest.lastTradeDate(ymd);
  ```
- 同時在 `RmOrderFeed.onLive()` 執行 `live.contract = refresh(live.contract, contract);` 後，立即查表套用先前已快取的同 `conId` 明細：
  ```java
  Contract known = live.contract == null || live.contract.conid() == 0 ? null : detailByConId.get(live.contract.conid());
  if (known != null) applyDetails(live.contract, known);
  ```
  這樣當策略先查完合約明細（進入 24 小時快取，不會再觸發 `onContractUpdated`）後才送單時，新訂單第一時間即可補上 `primaryExch`（如 `NASDAQ`）與 8 碼日期。
- 理由：
  - 優先採用 `c.lastTradeDate()`（若 `ContractDetails` 已提供），其次從 `c.lastTradeDateOrContractMonth()` 擷取首段 token 並經 `ymd()` 嚴格驗證 `\d{8}`。
  - 若 `lastTradeDateOrContractMonth` 為 6 碼合約月 `"202607"`，`ymd("202607")` 回傳 `null`，完整保留原規格語意。
  - 若 `lastTradeDateOrContractMonth` 為 `"20261223"` 或 `"20261223 16:00:00 US/Eastern"`，正確回傳 `"20261223"`，直接修復 `RM:IBKR:{account}:balance` 中 `OPT`／`FOP`／`FUT` 的 `pair` 與持倉 key。
  - 單一改動同時涵蓋 `RmAccountFeed`、`RmOrderBuilder`、`RmOrderFeed`，且零額外狀態或鎖競爭。

**替代方案考量**：
- *方案 B：維持 `RmPair` 只讀 `c.lastTradeDate()`，改在 `RmAccountFeed` 接 `ContractDetailsHandler` 查表補 `lastTradeDate`。*
  - 捨棄原因：新增 `RmAccountFeed` 對 `ContractDetailsHandler` 的耦合，且在首次買入成交後第一輪 `updatePortfolio`（`reqContractDetails` 尚未回傳前）仍會先寫出一輪 `pair: null` 的殘缺快照；而 `updatePortfolio` 自己本來就已經帶著精確的 8 碼 `"20261223"`，直接由 `RmPair.contractYmd` 解析既無競態又最簡潔。

## Risks / Trade-offs

- **[風險] 若未來某檔期貨在 `updatePortfolio` 真的只帶 6 碼合約月（無 8 碼日期），`pair` 仍會是 `null`** → 緩解：依現行規格，6 碼合約月本就不應拼成 `pair`；實務上 IB `updatePortfolio` 對 `OPT`/`FOP`/`FUT` 皆回傳 8 碼 `yyyyMMdd`（如日誌 `CBOE:OPT:USD-SPX@20261223@...` 與 `CME:FUT:...`）。

## Migration Plan

1. 建置部署新版 Gateway 並重啟後，下一輪（30 秒內）`AccountMV Download End` 寫出的 `RM:IBKR:{account}:balance` 就會立即帶出正確 `pair` 與 `{exchange}:{secType}:{pair}` key。
2. 無須清理 Redis 舊鍵（`RM:IBKR:{account}:balance` 為整份 JSON 覆寫），無須下游配合改版。
