# Design

## Context

見 [proposal.md](proposal.md) 的背景與動機。

目前實作現況：
- [GatewayController.java](../../../src/main/java/com/avalok/ib/GatewayController.java) 將非選擇權 top（`STK`、`IND`、`FUT`、`CASH`）存於 `_topTasks`（`TopMktDataHandler`），選擇權 top（`OPT`、`FOP`）存於 `_optionTopTasks`（`OptionTopMktDataHandler`），depth 存於 `_depthTasks`（`DeepMktDataHandler`）。
- 目前僅 `OptionTopMktDataHandler` 記錄 `subscribedAtMs`；`GatewayController.message()` 的 `case 2104` 僅判斷 `isUsoptOk(errorMsg)` 並立即呼叫 `resubscribeOptionTopOpenedBefore()`。
- 實測 log 證實：低流動性／休市標的長時間 0 tick，且連 `marketDataType()`（TWS 本機於 `2103` 斷線期間仍會發出）與 `tickReqParams()`（卡住的 streaming 請求仍可能收到 `minTick = Double.MAX_VALUE`）都無法可靠代表訂閱健康，因此不能靠「是否收到回調／報價」來決定重訂與否。
- TWS 每日 `09:15` 自動重連會在約 7 秒內連續發出 8–9 條不同場站的 `2104 OK:<farm>`。
- Redis CMD 執行緒（`subscribe*AndMarkHost`、`unsubscribe*AndMarkHost`）、IB Reader 執行緒（`message`）與 Timer 執行緒（`_postConnected` 及新增的 `2104` debounce）會併發存取訂閱狀態表。
- `restartMarketData()` 與 `resubscribeOptionTopOpenedBefore()` 重訂後未同步更新 `apiIdReqDataMap` 與 `subDataTopKeyMap`／`subDataDepthKeyMap`，且 `unsubscribeTopDataAndMarkHost()`／`unsubscribeDepthDataAndMarkHost()` 在尚有其他 host 訂閱時就提早清除了 `subData*KeyMap`。
- `TopMktDataHandler.tickSnapshotEnd()` 與 `OptionTopMktDataHandler.tickSnapshotEnd()` 未檢查是否已有買價或賣價即執行 `broadcastTop(true)`。

建置與程式約束：維持 Java 14 語法（不使用 `record`），不修改 `src/main/java/com/ib/`，不假設帳戶基礎幣別或依幣別猜場站，單元測試不得載入 `com.bitex.util.Redis`。

## Goals / Non-Goals

**Goals:**
- 將 `2104` 恢復機制推廣到所有行情場站，不假設任何市場存在常駐訂閱。
- 以確定性資產分區搭配安全退路，在零漏救（zero false negatives）的前提下盡可能隔離專職場站（`usopt`/`usopt.nj`、`cashfarm`、`usfuture`），並永遠排除 `_depthTasks`。
- 以短視窗合併（debounce）吸收多場站連發 `2104`，避免連鎖重訂與限流風暴。
- 確保重訂與訂閱／退訂／錯誤回報之間的併發與 `reqId` 狀態一致性。
- 避免無價格的 snapshot 結束對下游發出空盤口。

**Non-Goals:**
- 不改變 `317`、`2103`、`2105`、`2108` 既有「重訂全部 depth + top + option top」的觸發語意（僅補強其併發檢查與 `reqId` 映射更新）。
- 不依合約幣別或交易所推斷區域股指場站（如猜測 `USD` 必屬 `usfarm`），避免跨市場掛牌標的漏救。
- 不實作基於「多久沒收到 tick」的逾時重訂機制。

## Decisions

### Decision 1: 場站解析與位元遮罩分區（Deterministic Farm Partition + Safe Fallback）

- 從 `2104` 訊息擷取 `"OK:"` 後並 `trim()` 的場站名稱（無 `"OK:"` 或為空字串時忽略）。
- 以位元遮罩對應目標範圍：
  - `usopt`、`usopt.nj` → `RESUB_OPT_ALL`（重訂 `_optionTopTasks`）
  - `cashfarm` → `RESUB_CASH`（重訂 `_topTasks` 中 `secType == SecType.CASH`）
  - `usfuture` → `RESUB_FUTURE`（重訂 `_topTasks` 中 `secType == SecType.FUT` 與 `_optionTopTasks` 中 `secType == SecType.FOP`）
  - 其他任何場站（含 `usfarm`、`usfarm.nj`、`hfarm`、`afarm`、`cafarm`、`eufarm`、`jfarm` 或任何未知／未來新增場站）→ `RESUB_ALL_TOP`（重訂全部 `_topTasks` 與 `_optionTopTasks`）
- **替代方案考量**：
  - *方案 A：按回調／報價有無過濾* — 已被實測 log 推翻（低流動性與休市標的 0 tick、且卡住的訂閱仍可收到 `marketDataType` 與 `tickReqParams`）。
  - *方案 B：依幣別／交易所建立完整區域場站對照表* — 跨市場掛牌（如 LSE 的 USD ETF 走 `eufarm`）與 IB 場站更名會導致漏救，對交易系統風險過高。
  - *選擇本方案的原因*：專職場站語意 100% 明確，其餘全走安全退路，兼顧隔離性與零漏救。

### Decision 2: 短視窗合併（Debounce）吸收連發 `2104`

- 使用獨立的 daemon `Timer`（與既有 `connectTimer` 風格一致），預設合併視窗 `RESUB_2104_DEBOUNCE_MS = 1500L`。
- 以獨立鎖 `resub2104Lock` 保護三個欄位：`pending2104Mask`、`pending2104CutoffMs`、`pending2104Task`。
- 每次收到有效 `2104 OK:<farm>` 時，在 `resub2104Lock` 內執行：
  1. `pending2104Mask |= farmResubMask(farm)`
  2. `pending2104CutoffMs = Math.max(pending2104CutoffMs, eventTimeMs)`
  3. 取消尚未執行的 `pending2104Task` 並重新排程於 `resub2104DebounceMs` 後執行。
- Timer 到期執行時，先在 `resub2104Lock` 內原子取出並重設 `mask`／`cutoffMs`／`task`，**釋放 `resub2104Lock` 後**再檢查 `isConnected() && _apiController != null` 並執行實際重訂。
- **替代方案考量**：
  - *固定冷卻（throttle）而非滑動防抖（debounce）* — 若 `09:15:28` 先來 `hfarm` 立刻重訂，接著 `09:15:29` 來 `usfarm` 若被冷卻吞掉會漏救 `usfarm`；滑動 debounce 會把 7 秒內的連發合併並以最後一筆時間當 `cutoffMs`，不會漏救任何一場站。

### Decision 3: 訂閱時間戳與併發狀態鎖（`mktDataSubLock`）

- `TopMktDataHandler` 新增 `private final long subscribedAtMs = System.currentTimeMillis();` 與 `subscribedAtMs()` getter，與 `OptionTopMktDataHandler` 對齊。
- `GatewayController` 新增 `private final Object mktDataSubLock = new Object();`，保護 `_topTasks`、`_optionTopTasks`、`_depthTasks`、`_topShareHost`、`_depthShareHost`、`subDataTopKeyMap`、`subDataDepthKeyMap`、`apiIdReqDataMap` 的複合操作（包含 `subscribe*AndMarkHost`、`unsubscribe*AndMarkHost`、`handleSubscribeError`、`restartMarketData`、`resubscribeTopByScope`）。
- 鎖定順序不變量：`resub2104Lock` 與 `mktDataSubLock` **永不巢狀持有**（`flushPending2104Resubscribe` 必先釋放 `resub2104Lock` 再進入 `mktDataSubLock`），消除死鎖可能。
- 背景重訂（`resubscribeTopByScope` 與 `restartMarketData`）在 `mktDataSubLock` 內逐筆檢查：
  1. 仍處於連線狀態（`isConnected() && _apiController != null`）。
  2. map 目前對應的 handler 仍是該候選實例（`_topTasks.get(jobKey) == h`／`_optionTopTasks.get(jobKey) == h`／`_depthTasks.get(jobKey) == h`）。
  3. 對應的 `_topShareHost.get(jobKey)`（或 `_depthShareHost.get(jobKey)`）非空。
  通過才執行取消、重訂、更新 `reqId` 映射與寫回 Redis `"1"`；若中途已被退訂或被新訂閱取代則直接跳過。

### Decision 4: 重訂與多 host 退訂時同步維護 `apiIdReqDataMap` 與 `subData*KeyMap`

- 修正 `unsubscribeTopDataAndMarkHost` 與 `unsubscribeDepthDataAndMarkHost`：僅在最後一個訂閱者離開（`hosts == null || hosts.isEmpty()`）真正取消 IB 訂閱時，才移除 `subData*KeyMap` 與 `apiIdReqDataMap` 對應條目，避免還有其他 host 訂閱時提早失去錯誤映射。
- 新增內部 helper `rebindTopReqId(String jobKey, int newQid)` 與 `rebindDepthReqId(String jobKey, int newQid)`：
  - 若 `subData*KeyMap` 已有舊 `SubData`，自 `apiIdReqDataMap` 移除舊 `apiId` 並取得舊 `hostName`；若該 `hostName` 已不在活躍 host 集合中，改取集合中任一現存 host。
  - 以新 `newQid` 寫回 `apiIdReqDataMap` 與 `subData*KeyMap`（狀態 `SubState.SUCCESS`）。
- `resubscribeTopByScope` 與 `restartMarketData` 每次重訂完成後皆呼叫此 helper，確保重訂後的 `354`／`10089` 仍能正確將 `IBGateway:SubTop`／`SubDepth` 寫成 `"2"`。

### Decision 5: `tickSnapshotEnd()` 僅於有買價或賣價時廣播

- 在 `TopMktDataHandler` 與 `OptionTopMktDataHandler` 的 `tickSnapshotEnd()` 中維持 `tickDataInited = true;`，但僅當 `topBids[0].getDouble("p") != null || topAsks[0].getDouble("p") != null` 時才呼叫 `broadcastTop(true)`。
- 此條件與既有 `tickSize()` 內檢查 `getDouble("p") != null` 一致，不改變已有報價時的廣播行為，僅擋掉完全空白的 `[[{}],[{}]]` 廣播。

### 可測性設計（不載入 `Redis`）

- 依照 `AGENTS.md`（測試不得載入 `com.bitex.util.Redis`），可將純邏輯（如 `extractOkFarm`、`farmResubMask`、`matchesTop`、`matchesOptionTop`、`hasTopPrice`）維持 package-private static 或獨立小 helper；並在不觸發 `Redis` 靜態初始化的前提下，為 `TopMktDataHandler`／`OptionTopMktDataHandler` 與 `2104` 合併／分區／併發狀態邏輯設計可隔離驗證的介面（任何只給測試用的注入點需依規範標註 `Test only`）。

## Risks / Trade-offs

- **[短視窗延遲] 單一 farm 喚醒後重訂晚 1.5 秒** → 相較於原本可能卡死數小時完全可接受，且可讓 TWS 在 `2104` 後有短暫緩衝完成內部路由初始化；若連續多個 `2104` 持續超過視窗（例如 7 秒內每 0.8 秒來一條），會在最後一條後 1.5 秒一次觸發，總延遲小於 10 秒。
- **[跨股指市場重訂] 股指 farm（如 `eufarm`）喚醒時會重訂正在串流的他區股指（如 `hfarm`）** → 此為「不靠幣別猜測、確保零漏救」的刻意取捨；且 `2104` 喚醒每日僅發生數次，配合空 snapshot 過濾與併發保護後對下游影響極小。
- **[`mktDataSubLock` 持有期間呼叫 IB API 與 Redis]** → IB socket write 與本地 Redis `hset` 均為毫秒級操作，且訂閱／重訂頻率極低；鎖定粒度覆蓋所有狀態表可避免細粒度鎖帶來的狀態不一致或死鎖。
- **[`subscribeTopData` 送出兩筆請求（snapshot + stream）但 `apiIdReqDataMap` 僅記錄 stream 的 `qid`]** → 與既有 `subscribeTopDataAndMarkHost` 行為一致，IB 對無權限合約會對 stream reqId 回報 `354`／`10089`；維持單一映射避免額外複雜度。

## Migration Plan

- 純程式碼變更，無外部 schema、設定檔或 Redis key 格式變更。
- 部署後觀察每日 `09:15` TWS 重連與各市場開盤首筆訂閱（`2104` 觸發與合併重訂 log），確認無連鎖重訂風暴、無空盤口廣播且首筆訂閱能即時恢復報價。
- 若需回滾，直接 revert 對應 commit 即可恢復原狀。
