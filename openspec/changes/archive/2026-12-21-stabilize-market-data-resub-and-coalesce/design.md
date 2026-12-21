# Design

## Context

見 [proposal.md](proposal.md) 的背景與動機。

從 `ib_gateway.2026-12-19.log` 與現行程式碼核對出的技術根因：
- [GatewayController.java](../../../src/main/java/com/avalok/ib/GatewayController.java) 的 `subscribeTopData()` 同毫秒對同一合約送出 `snapshot=true` 與 `snapshot=false` 兩筆請求，且每次呼叫都重複送出連線級別的 `reqMktDataType(MarketDataType.DELAYED)`。4/4 實測僵死個案（`P7285.0`、`C7330.0`、`C7310.0`、`C7305.0`）皆為 `snapshot=true` 搶走 `marketDataType(3)`／`code:10167`，導致 `snapshot=false` streaming 永久停在無權限 live 模式。
- `case 2105`（HMDS 歷史場站斷線）、`case 2103`（場站斷線）與 `case 2108`（場站閒置）目前均直接呼叫 `restartMarketData()`，在 57ms 內傾倒上百筆請求且與 `2104` 形成雙重重訂。
- `case 2104` 的 `farmResubMask` 將 `usfarm`/`hfarm`/`jfarm`/`afarm`/`cafarm`/`eufarm` 全部歸為 `RESUB_ALL_TOP`，導致亞太／歐洲股指場站閃斷時誤重訂美股選擇權。
- [TopMktDataHandler.java](../../../src/main/java/com/avalok/ib/handler/TopMktDataHandler.java) 與 [OptionTopMktDataHandler.java](../../../src/main/java/com/avalok/ib/handler/OptionTopMktDataHandler.java) 於每次 `BID_SIZE`/`ASK_SIZE` 立即同步廣播，造成同 TCP 封包內先廣播單邊空盤口或 `[新 bid, 舊 ask]` 假倒掛；且兩者的 `nowMarketDataType` 欄位從未賦值，重複 `marketDataType(3)` 會將 `delayMs` 洗回 `null`。

程式約束：維持 Java 14 語法（不使用 `record`），不修改 `src/main/java/com/ib/`，不寫死帳戶基礎幣別，測試不得載入 `com.bitex.util.Redis`。

## Goals / Non-Goals

**Goals:**
- 徹底消除因 `snapshot=true` 競態與批次爆量引起的選擇權串流僵死問題。
- 移除 `2105`/`2103`/`2108` 的無關與雙重全體重訂，將 `317` 收斂為 depth-only，並讓 `2104` 精準隔離美區與非美區選擇權及已知股指場站。
- 透過 leading-edge 固定上限微聚合大幅消除 `full_odbk_channel` 單邊空盤口與同毫秒假倒掛，同時保留合法單邊報價與亞毫秒成對推播延遲。
- 修正 `nowMarketDataType` 賦值缺陷，保護下游 `serverMs - delayMs` 單調遞增檢查。

**Non-Goals:**
- 不重新啟用全域 `IBApiController.twsAPIRateControl()`（避免影響下單、查單、帳戶更新等低延遲指令；改於批次行情重訂內做專屬 pacing）。
- 不改變 `SubTop`/`SubDepth` 的 Redis key 格式與 `"1"`/`"2"` 語意，也不改變 `full_odbk_channel` JSON 陣列格式 `[bids, asks, timestamp, delayMs]`。

## Decisions

### Decision 1: 選擇權美區／非美區判定（`OptionRegion`）

- 在 `GatewayController` 定義 package-private enum `OptionRegion { US, NON_US, UNKNOWN }`，並將判定結果保存於 `OptionTopMktDataHandler`（建構子傳入，預設 `UNKNOWN` 以相容既有呼叫）。
- 判定函式 `classifyOptionRegion(IBContract contract, JSONObject contractDetail)`（純函式、不寫死任何幣別）：
  1. 收集合約 `exchange()` 與 `contractDetail.getString("validExchanges")`（逗號切分、trim、大寫）：
     - 若包含任一美股選擇權交易所集合成員（`CBOE`、`CBOE2`、`OPRA`、`NASDAQOM`、`PHLX`、`AMEX`、`ISE`、`BOX`、`MIAX`、`BATS`、`GEMINI`、`MERCURY`、`PEARL`、`EMERALD`、`MEMX`、`PSE`、`ARCA`、`EDGX`、`NASDAQBX`、`SAPPHIRE`）→ 回傳 `OptionRegion.US`。
     - 否則若包含任一非 `"SMART"` 的非空交易所（如 `SEHK`、`HKFE`、`EUREX`、`DTB`、`OSE.JPN`、`SNFE`、`ASX`、`CDE`、`FTA`、`ICEEU` 等）→ 回傳 `OptionRegion.NON_US`。
  2. 若步驟 1 僅見 `"SMART"` 或無資料，改查 `contractDetail.getString("timeZoneId")`：
     - 若為美區時區（`US/Eastern`、`US/Central`、`US/Mountain`、`US/Pacific`、`America/New_York`、`America/Chicago`）→ 回傳 `OptionRegion.US`。
     - 否則若為非空明確非美時區（如 `Asia/...`、`Europe/...`、`Australia/...`、`MET`、`CET`、`GMT`）→ 回傳 `OptionRegion.NON_US`。
  3. 兩者皆無法判斷時回傳 `OptionRegion.UNKNOWN`。
- **驗證 SPXW（`exchange="SMART"`、`currency="USD"`、無 `primaryExch`）**：`contractDetail.validExchanges` 含 `CBOE`（即使缺失，`timeZoneId` 亦為 `US/Central`／`America/Chicago`），步驟 1 即精準判定為 `OptionRegion.US`，不會落入 `UNKNOWN`。加拿大 `CDE` 選擇權在步驟 1 即因 `CDE` 判為 `NON_US`，不受美東時區重疊影響。

### Decision 2: `2104` 分區位元遮罩與事件觸發收斂

- 擴充 `GatewayController` 的 `2104` 位元遮罩：
  - `RESUB_US_OPT`：`usopt`、`usopt.nj` → `_optionTopTasks` 中 `region != OptionRegion.NON_US`（即 `US` 與 `UNKNOWN`）。
  - `RESUB_CASH`：`cashfarm` → `_topTasks` 中 `secType == SecType.CASH`。
  - `RESUB_FUTURE`：`usfuture` → `_topTasks` 中 `secType == SecType.FUT` 與 `_optionTopTasks` 中 `secType == SecType.FOP`。
  - `RESUB_STOCK_TOP`：`usfarm`、`usfarm.nj` → `_topTasks` 中 `secType != SecType.CASH && secType != SecType.FUT`（絕不觸及任何選擇權）。
  - `RESUB_NON_US_STOCK_AND_OPT`：`hfarm`、`jfarm`、`afarm`、`cafarm`、`eufarm` → `_topTasks` 中非 `CASH`/非 `FUT` + `_optionTopTasks` 中 `secType == SecType.OPT && region != OptionRegion.US`（即 `NON_US` 與 `UNKNOWN`，絕不觸及美區選擇權）。
  - `RESUB_ALL_TOP`：其他任何未列舉場站 → 全部 `_topTasks` + `_optionTopTasks`（安全退路）。
- 事件路由收斂：
  - `case 2105`：改呼叫 `super.message(...)`（只 log），不再重訂。
  - `case 2103`：改呼叫 `super.message(...)`（只 log），等場站恢復的 `2104` 統一分區重訂。
  - `case 2108`：改呼叫 `super.message(...)`（只 log），不干擾其他健康場站。
  - `case 317`：改呼叫 `resubscribeDepthOnly()`，僅重訂 `_depthTasks`。
  - `case 1102`：呼叫 `super.message(...)` 後重設 `mktDataTypeController = null` 並呼叫 `ensureDelayedMarketDataType()` 補送 1 次 `reqMktDataType(DELAYED)`。
  - `_postConnected()`：維持呼叫 `restartMarketData()`（重訂全部活躍 depth、top 與選擇權 top）。

### Decision 3: 單一 streaming 訂閱、單次 `reqMktDataType` 與 30ms Pacing

- **移除 `snapshot=true`**：`subscribeTopData` 對 `OPT`/`FOP` 僅建立單一 `OptionTopMktDataHandler` 並呼叫一次 `reqOptionMktData(..., snapshot=false, ...)`；對非選擇權僅建立單一 `TopMktDataHandler` 並呼叫一次 `reqTopMktData(..., snapshot=false, ...)`。
- **單次 `reqMktDataType`**：
  - 新增 `private volatile IBApiController mktDataTypeController = null;` 與 `ensureDelayedMarketDataType(boolean force)`：僅在 `force == true` 或 `mktDataTypeController != _apiController` 時呼叫 `_apiController.reqMktDataType(MarketDataType.DELAYED)` 並記錄 `mktDataTypeController = _apiController`。
  - 於批次重訂（`restartMarketData`、`resubscribeDepthOnly`、`resubscribeTopByScope`）開始前以 `force = true` 呼叫 1 次（確認有目標後再送）；於 `case 1102` 以 `force = true` 呼叫 1 次；於單筆 `subscribeTopDataAndMarkHost`／`subscribeDepthDataAndMarkHost` 以 `force = false` 呼叫。`subscribeTopData` 與 `subscribeDepthData` 內部不再呼叫 `reqMktDataType`。
- **30ms per-contract pacing 與逐筆鎖定**：
  - 定義常數 `RESUB_PACING_MS = 30L`。
  - `resubscribeTopByScope`、`resubscribeDepthOnly`、`restartMarketData` 先在 `mktDataSubLock` 內快照候選清單並送出一次 `reqMktDataType`，隨即**釋放鎖**；迴圈中每筆重訂：
    1. 進入 `synchronized (mktDataSubLock)`，再次檢查 `isConnected() && _apiController != null`、map 目前實例 `== h`、且 shareHost 集合非空。若不符則跳過（排隊期間已退訂的合約絕不復活）。
    2. 呼叫 `unsubscribe*`（同時呼叫舊 handler 的 `close()` 取消任何待發微聚合任務）、`subscribe*`、`rebindReqId`、`cacheSubKey("1")`。
    3. 釋放 `mktDataSubLock`；若尚有下一筆實際候選且未中斷，執行 `sleep(RESUB_PACING_MS)`。
  - 注意：`resubscribeTopByScope` 跑在 `resub2104Timer` 執行緒、`restartMarketData` 跑在 `connectTimer` 執行緒，皆非 IB EReader 執行緒，pacing `sleep` 不會阻塞 IB 收包；`case 317` 的 `resubscribeDepthOnly` 最多僅 3 筆 depth（<= 60ms），影響極微。

### Decision 4: Leading-edge 固定上限微聚合（5ms）與 `delayMs` 修正

- 在 `TopMktDataHandler` 與 `OptionTopMktDataHandler` 共用單一輕量 daemon `ScheduledExecutorService`（單執行緒 `MktDataTopFlush`，避免每個 handler 建一支 timer thread），定義常數 `TOP_COALESCE_MS = 5L`。
- 每個 handler 內部狀態由 `private final Object topLock = new Object();` 保護：
  - `private boolean bidDirty = false;`
  - `private boolean askDirty = false;`
  - `private boolean closed = false;`
  - `private ScheduledFuture<?> pendingFlush = null;`
- 更新流程：
  - `tickPrice` 在 `topLock` 內更新 `bidPrice`/`topBids[0].put("p", ...)` 或 `askPrice`/`topAsks[0].put("p", ...)`。
  - `tickSize` 在 `topLock` 內更新 `topBids[0].put("s", ...)` 或 `topAsks[0].put("s", ...)`；若對應邊 `"p" != null && tickDataInited && !closed`：
    - 設 `bidDirty = true`（或 `askDirty = true`）。
    - 若 `bidDirty && askDirty`（同視窗內雙邊皆更新）：取消 `pendingFlush` 並立刻快照 payload、釋放鎖後執行 `Redis.exec`（亞毫秒成對發布）。
    - 否則若 `pendingFlush == null`（leading-edge 第一筆）：排程 `TOP_COALESCE_MS` 後執行 `flushPendingTop()`；若 `pendingFlush != null` 則**不重置計時器**，確保固定上限 5ms 必 flush。
  - `flushPendingTop()` 在 `topLock` 內檢查 `!closed && (bidDirty || askDirty)`，清空 `bidDirty = askDirty = false`、`pendingFlush = null`，以當前 `System.currentTimeMillis()` 與當前 `delayMs` 快照出要發布的 JSON 字串，**釋放 `topLock` 後**執行 `Redis.exec`（避免 Redis I/O 阻塞 IB EReader 的 `tickPrice`/`tickSize`）。
  - `close()` 在 `topLock` 內設 `closed = true`、`bidDirty = askDirty = false` 並取消 `pendingFlush`；`GatewayController.unsubscribeTopData()` 於取消 IB 訂閱時呼叫舊 handler 的 `close()`。
- **`nowMarketDataType` 與 `delayMs` 修正**：
  - 在兩者的 `marketDataType(int)` 中於 `topLock` 內執行：
    - `if (marketDataType == 1) { delayMs = 0L; } else if (nowMarketDataType == null || nowMarketDataType != marketDataType) { delayMs = null; }`
    - **`nowMarketDataType = marketDataType;`**（補上原本遺漏的賦值！）。
  - `tickString()` 更新 `delayMs` 亦納入 `topLock` 保護，確保讀取 `delayMs` 時執行緒安全且不會被重複 `marketDataType(3)` 洗回 `null`。

## Risks / Trade-offs

- **[單邊更新最大延遲 +5ms]** → 下游已確認 5–10ms 完全可接受，且雙邊成對更新會提早 flush（< 1ms），同時消除 274 次單邊空包與 367 次同毫秒假倒掛。
- **[`2103` 不立刻重訂，完全仰賴隨後的 `2104`]** → 實測 3 天 log 顯示每次 `2103` 必跟同場站 `2104`（0.7s–22s）；且在 `2103` 斷線當下重訂本就會失敗或導致雙重重訂。若發生整條 TWS 斷線則仍由 `_postConnected()` 觸發全部重訂。
- **[若未來出現未列舉的新美股選擇權交易所]** → `classifyOptionRegion` 在 `validExchanges` 缺漏時有 `timeZoneId` 次要判斷，仍無法判斷時落入 `UNKNOWN` 安全退路，絕不漏救。
- **[`unsubscribeTopData` 與新 handler 啟動間的微聚合競爭]** → `unsubscribeTopData` 先呼叫舊 handler 的 `close()` 再建立新 handler，確保舊 handler 不會在 5ms 後以過期盤口覆蓋新 handler 的推播。

## Migration Plan

- 純程式碼變更，無 Redis key、指令或資料格式破壞性異動。
- 部署後比對美股交易時段 log 與 Redis `full_odbk_channel` 統計，確認：(1) `2105`/`2103`/`2108` 不再觸發全體重訂；(2) 每檔僅送 1 筆 `snapshot=false` 且批次重訂平滑節流；(3) 不再出現個別選擇權僵死；(4) 單邊空盤口與同毫秒假倒掛大幅下降且 `delayMs` 保持有效。
- 若需回滾，直接 revert commit 即可。
