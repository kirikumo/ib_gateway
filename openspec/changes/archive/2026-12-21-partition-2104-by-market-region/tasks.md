# Tasks

## 1. Handler 統一 MarketRegion 欄位

- [x] 1.1 在 `src/main/java/com/avalok/ib/handler/TopMktDataHandler.java` 新增 `public enum MarketRegion { US, CA, HK_APAC, JP, AU, EU, UNKNOWN }`、`marketRegion` 欄位、`marketRegion()` getter 與接收 `MarketRegion` 的 6 參數建構子（保留既有 5 參數建構子預設 `MarketRegion.UNKNOWN`），確保既有測試相容且不觸發 `Redis` 載入。
- [x] 1.2 在 `src/main/java/com/avalok/ib/handler/OptionTopMktDataHandler.java` 移除舊 `OptionRegion`，改用 `TopMktDataHandler.MarketRegion`、`marketRegion()` getter 與相容建構子（4 參數預設 `MarketRegion.UNKNOWN`，5 參數接收 `MarketRegion`）。

## 2. GatewayController 全區域判定與 2104 分區配對

- [x] 2.1 在 `src/main/java/com/avalok/ib/GatewayController.java` 以 5 層優先序 `classifyMarketRegion(IBContract, JSONObject)`（非 `SMART` `exchange` → `primaryExch` → 無跨區衝突之 `validExchanges` → 明確 `timeZoneId` → `UNKNOWN`，全程不讀取 `currency`）取代 `classifyOptionRegion`，並於 `subscribeTopData`、`subscribeTopDataAndMarkHost`、`resubscribeOneTop`、`resubscribeOneOptionTop` 傳遞與保留 `MarketRegion`。
- [x] 2.2 更新 `GatewayController.java` 的 `farmResubMask`、`matchesTop`、`matchesOptionTop` 與 `resubscribeTopByScope`，完成 `usfarm`/`usfarm.nj`、`usopt`/`usopt.nj`、`usfuture`/`usfuture.nj`、`cashfarm`、`hfarm`、`jfarm`、`afarm`、`cafarm`、`eufarm`/`eufarmnj` 與未知場站的全區域對稱配對（含非美期貨 `FUT`/`FOP` 與 `UNKNOWN` 安全退路）。

## 3. 編譯、測試與變更檢查

- [x] 3.1 以 Java 17 以上環境執行 `mvn test`（維持 `pom.xml` Java 14 source/target，不修改 `src/main/java/com/ib/`，未要求時不新增測試檔案），確認編譯與既有測試全部通過。
- [x] 3.2 檢查 `git diff`，確認只變更目標檔案（`GatewayController.java`、`TopMktDataHandler.java`、`OptionTopMktDataHandler.java`）、縮排與括號風格一致，且註解僅用英文並符合 `AGENTS.md` 規範。

## Workflow follow-up

- 實作並驗證完成後，使用 `/openspec-archive-change` 將規格 delta 同步至主規格並封存變更。
