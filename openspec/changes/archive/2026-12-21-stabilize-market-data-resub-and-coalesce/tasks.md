# Tasks

## 1. Handler 微聚合推播、關閉保護與 delayMs 修正

- [x] 1.1 在 `src/main/java/com/avalok/ib/handler/TopMktDataHandler.java` 與 `src/main/java/com/avalok/ib/handler/OptionTopMktDataHandler.java` 新增共用 daemon 單執行緒排程器、`topLock`、`close()` 取消待發任務機制，以及 5ms leading-edge 固定上限微聚合（雙邊 `bidDirty && askDirty` 時提早取消排程並立即快照發布；單邊於固定上限到期發布；在 `topLock` 內快照 JSON 字串後釋放鎖再執行 `Redis.exec`），並驗證 `broadcastTop == false` 的既有測試路徑不觸發 `Redis` 載入。
- [x] 1.2 在 `TopMktDataHandler.java` 與 `OptionTopMktDataHandler.java` 的 `marketDataType(int)` 補上 `nowMarketDataType = marketDataType;` 賦值，並將 `delayMs` 於 `marketDataType`、`tickString` 與快照發布中的讀寫納入 `topLock` 保護，確認重複 `marketDataType(3)` 不再將已計算的 `delayMs` 洗回 `null`。
- [x] 1.3 在 `OptionTopMktDataHandler.java` 新增選擇權區域欄位（`OptionRegion` 或等效欄位與 getter，相容既有建構子預設 `UNKNOWN`），供 `GatewayController` 於 `2104` 重訂時依美區／非美區分區判斷。

## 2. GatewayController 單一 streaming 訂閱與單次 reqMktDataType

- [x] 2.1 在 `src/main/java/com/avalok/ib/GatewayController.java` 的 `subscribeTopData` 移除多餘的 `snapshot=true` 請求，讓 top 與選擇權 top 皆僅建立單一 handler 並送出單一 `snapshot=false` streaming 請求；並於 `unsubscribeTopData` 取消 IB 訂閱時呼叫舊 handler 的 `close()`。
- [x] 2.2 在 `GatewayController.java` 新增 `ensureDelayedMarketDataType(boolean force)` 與 `mktDataTypeController` 追蹤，移除 `subscribeTopData`／`subscribeDepthData` 內逐筆呼叫 `reqMktDataType(MarketDataType.DELAYED)`；改為於單筆訂閱首次連線時送出一次、於 `case 1102` 補送一次，並於各批次重訂（`2104`、`317`、`restartMarketData`）開始前統一送出一次。

## 3. 斷線事件收斂、2104 美區／非美區分區與 30ms Pacing

- [x] 3.1 在 `GatewayController.java` 實作 `classifyOptionRegion(IBContract, JSONObject)`（依 `exchange` 與 `contractDetail.validExchanges` 判斷美股選擇權交易所與非美交易所，次要依 `timeZoneId`，缺失時退回 `UNKNOWN`），於 `subscribeTopDataAndMarkHost` 傳入並於重訂時沿用，確認無 `primaryExch` 的 `SMART` 美股選擇權（如 SPXW）歸為 `US` 且不寫死任何幣別。
- [x] 3.2 更新 `GatewayController.java` 的 `2104` 位元遮罩與配對函式（`usopt`/`usopt.nj` → 美區與未知選擇權；`cashfarm` → `CASH`；`usfuture` → `FUT`+`FOP`；`usfarm`/`usfarm.nj` → 非 `CASH`/非 `FUT` top；`hfarm`/`jfarm`/`afarm`/`cafarm`/`eufarm` → 非 `CASH`/非 `FUT` top 與非美區及未知選擇權；未知場站 → 全部 top + 選擇權），並收斂 `message()`：`case 2105`、`case 2103`、`case 2108` 僅交由 `super.message` 記錄不再觸發重訂、`case 317` 改呼叫 `resubscribeDepthOnly()` 僅重訂 `_depthTasks`。
- [x] 3.3 在 `resubscribeTopByScope`、`resubscribeDepthOnly` 與 `restartMarketData` 加入 `30ms` per-contract pacing，並改為逐筆取得 `mktDataSubLock`（不跨 `sleep` 持鎖），每筆出列時重新驗證仍連線、handler 實例未變且 shareHost 非空後才取消、重訂、更新 `rebindReqId` 與寫回 Redis `"1"`。

## 4. 編譯、測試與變更檢查

- [x] 4.1 以 Java 17 以上環境執行 `mvn test`（維持 `pom.xml` Java 14 source/target，不修改 `src/main/java/com/ib/`，未要求時不新增測試檔案），確認編譯與既有測試全部通過。
- [x] 4.2 檢查 `git diff`，確認只變更目標檔案（`GatewayController.java`、`TopMktDataHandler.java`、`OptionTopMktDataHandler.java`）、縮排與括號風格一致，且註解僅用英文並符合 `AGENTS.md` 規範。

## Workflow follow-up

- 實作並驗證完成後，使用 `/openspec-archive-change` 將規格 delta 同步至主規格並封存變更。
