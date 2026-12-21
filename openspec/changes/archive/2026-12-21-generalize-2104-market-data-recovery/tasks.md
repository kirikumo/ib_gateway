# Tasks

## 1. Handler 訂閱時間戳與空盤口保護

- [x] 1.1 在 `src/main/java/com/avalok/ib/handler/TopMktDataHandler.java` 新增 `private final long subscribedAtMs = System.currentTimeMillis();` 與 `subscribedAtMs()` getter（與 `OptionTopMktDataHandler` 對齊），並檢查無語法或可見度問題。
- [x] 1.2 在 `src/main/java/com/avalok/ib/handler/TopMktDataHandler.java` 與 `src/main/java/com/avalok/ib/handler/OptionTopMktDataHandler.java` 的 `tickSnapshotEnd()` 加入價格檢查（僅於 `topBids[0].getDouble("p") != null || topAsks[0].getDouble("p") != null` 時呼叫 `broadcastTop(true)`），驗證無買賣價時不再廣播空盤口且 `tickDataInited` 仍設為 `true`。

## 2. GatewayController 全場站 2104 資產分區與合併重訂

- [x] 2.1 在 `src/main/java/com/avalok/ib/GatewayController.java` 以 `extractOkFarm(String)` 與位元遮罩分區（`usopt`/`usopt.nj` → 僅選擇權 top；`cashfarm` → 僅 `CASH` top；`usfuture` → `FUT` top + `FOP` 選擇權 top；其餘所有場站 → 全部 top + 選擇權 top）取代 `isUsoptOk(String)`，並實作 `matchesTop`／`matchesOptionTop` 判定；驗證 `_depthTasks` 完全不納入任何 `2104` 重訂範圍。
- [x] 2.2 在 `src/main/java/com/avalok/ib/GatewayController.java` 新增獨立 daemon `Timer` 與 `resub2104Lock` 短視窗合併（預設 `1500ms`），於 `case 2104` 執行 `super.message(...)` 後呼叫 `schedule2104Resubscribe(errorMsg, System.currentTimeMillis())`；合併視窗內持續累積遮罩並以最新 `2104` 時間更新 `cutoffMs`，到期後先釋放 `resub2104Lock` 再於連線有效時執行單輪 `resubscribeTopByScope(mask, cutoffMs)`，無符合目標或已斷線時安靜略過。

## 3. 併發安全與 reqId 錯誤狀態映射一致性

- [x] 3.1 在 `src/main/java/com/avalok/ib/GatewayController.java` 加入 `mktDataSubLock`，保護 `subscribeTopDataAndMarkHost`、`unsubscribeTopDataAndMarkHost`、`subscribeDepthDataAndMarkHost`、`unsubscribeDepthDataAndMarkHost`、`handleSubscribeError`、`restartMarketData` 與 `resubscribeTopByScope` 的狀態讀寫；並確保 `resub2104Lock` 與 `mktDataSubLock` 不巢狀持有。
- [x] 3.2 在 `resubscribeTopByScope` 與 `restartMarketData` 逐筆重訂前於 `mktDataSubLock` 內驗證仍連線、當前 map 仍指向同一個 handler 實例且對應 shareHost 集合非空，防止背景重訂復活已退訂合約或覆蓋新訂閱。
- [x] 3.3 修正 `unsubscribeTopDataAndMarkHost`／`unsubscribeDepthDataAndMarkHost` 僅於最後一個訂閱者離開時移除 `subData*KeyMap` 與 `apiIdReqDataMap`，並新增 `rebindTopReqId`／`rebindDepthReqId` 於 `resubscribeTopByScope` 與 `restartMarketData` 每次重訂後同步更新新 `qid` 映射；驗證重訂後收到 `354`／`10089` 時 `handleSubscribeError` 可將對應 `SubTop`／`SubDepth` 寫為 `"2"`。

## 4. 編譯、測試與變更檢查

- [x] 4.1 以 Java 17 以上環境執行 `mvn test`（維持 `pom.xml` Java 14 source/target，不修改 `src/main/java/com/ib/`，未要求時不新增測試檔案），確認編譯與既有測試全部通過。
- [x] 4.2 檢查 `git diff`，確認只變更目標檔案（`GatewayController.java`、`TopMktDataHandler.java`、`OptionTopMktDataHandler.java`）、縮排與括號風格一致，且註解符合 `AGENTS.md` 規範（僅英文且精簡）。

## Workflow follow-up

- 實作並驗證完成後，使用 `/openspec-archive-change` 將規格 delta 同步至主規格並封存變更。
