# Design

## Context

動機與背景見 [proposal.md](proposal.md)。檢視現有程式碼後，有三個關鍵架構約束直接影響本設計：

1. **禁止修改 `src/main/java/com/ib/`**：vendored `ApiController` 在期權參數與合約查詢上有三個既有限制：
   - `m_secDefOptParamsReqMap` 與 `m_contractDetailsMap`／`m_contractDetailsListMap` 皆為非執行緒安全的 `HashMap`，但實際上 Redis 指令執行緒會寫入，而 `IB-Msg-Processor` 執行緒會讀取／移除。
   - `ApiController.securityDefinitionOptionalParameterEnd(reqId)` 只呼叫 `get(reqId)` 而未移除項目，且 `ApiController.error(id, ...)` **完全沒有**通知 `m_secDefOptParamsReqMap`，會造成錯誤時永不結束且 map 持續洩漏。
   - `ApiController.reqContractDetails` 在 `!checkConnection()` 時靜默 `return`，不會呼叫 callback，導致 `GatewayController.queryContractListToRedis` 誤回傳上一筆的 `lastReqId()`。
2. **多執行緒邊界**：Redis 指令由 `GatewayController.newCommandPubSub()` 執行緒處理；IB 回覆與錯誤由 `ResilientApiController` 啟動的 `IB-Msg-Processor` 執行緒處理；斷線與關機收尾分別由 `_postDisconnected()` 與 JVM shutdown hook 執行。
3. **測試約束**：既有單元測試為 JUnit 4 且不得載入 `com.bitex.util.Redis`（載入即建連線池），Java 原始碼目標版本為 Java 14（不使用 `record`）。

## Goals / Non-Goals

**Goals:**
- 以執行緒安全且無 map 洩漏的方式支援 `FIND_SEC_DEF_OPT_PARAMS` 與 `FIND_CONTRACTS_TO_REDIS` 的在途追蹤、TWS 錯誤派發與斷線／關機關聯收尾。
- 共用一套輕量、可注入時鐘與寫入回呼（便於無 Redis 單測）的「10 分鐘記憶體快取＋同條件 in-flight 去重」協調器。
- 維持 `IBGateway:ReqIdSecDefOptParams:{id}` 與 `IBGateway:ReqIdContract:{id}` 永遠寫入合法 JSON 陣列（TTL 300 秒），且所有失敗路徑皆立即收尾。

**Non-Goals:**
- 不修改 `src/main/java/com/ib/` 內任何檔案。
- 不改變 `FIND_CONTRACTS`（`queryContractListWithCache`）既有的 24 小時 `IBGateway:Contract:{shortName}` 快取語意與 `ContractDetailsHandler.findDetails` 流程。
- 不在 Gateway 端替下游猜測或自動反查底層標的 `conid`（維持由下游先查底層標的再傳入 `underlyingConId`）。
- 不在本次變更中修改 AccountMV 定期自動查 `NASDAQ` vs `ISLAND` 股票的既有行為。

## Decisions

### 1. 在 `ResilientApiController` 自行接管 `reqSecDefOptParams` 與 `reqContractDetails` 的執行緒安全派發
- **做法**：在 `ResilientApiController` 維護兩個 `ConcurrentHashMap<Integer, ...>`（`secDefOptParamsPending` 與 `contractDetailsPending`），直接透過 `client()`（`ApiController.client()`）與 `nextReqId`（沿用 `ApiController` 的 `m_reqId` 遞增，或由 `IBApiController` 透過反射取得／同步遞增）發送 `client().reqSecDefOptParams(...)` 與 `client().reqContractDetails(...)`，並覆寫：
  - `securityDefinitionOptionalParameter(reqId, ...)` → 累積項目至對應 pending 狀態
  - `securityDefinitionOptionalParameterEnd(reqId)` → `remove(reqId)` 並呼叫完成回呼
  - `contractDetails(reqId, detail)` / `bondContractDetails(reqId, detail)` → 若屬 `contractDetailsPending` 則累積，否則委派 `super`（保留既有 `reqContractDetails(contract, IContractDetailsHandler)` 路徑不受影響）
  - `contractDetailsEnd(reqId)` → 若屬 `contractDetailsPending` 則 `remove(reqId)` 並呼叫完成回呼，否則委派 `super`
  - `error(id, errorTime, errorCode, errorMsg, advancedOrderRejectJson)` → 先檢查並 `remove(id)` 於 `secDefOptParamsPending` 與 `contractDetailsPending`，若有命中則以失敗／空結果結束該請求，最後仍呼叫 `super.error(...)` 維持既有錯誤廣播與日誌
  - 提供 `failAllPending()`：於 `_postDisconnected()` 與 shutdown hook 呼叫，逐一 `remove` 兩個 map 的所有在途請求並以失敗狀態完成（確保每個在途請求只會被完成一次，使用 `AtomicBoolean` 防止與 `IB-Msg-Processor` 競態重複寫入）
- **替代方案**：直接透過 `ApiController.reqSecDefOptParams` 與 `ApiController.reqContractDetails` 再在外部多包一層 map。
  - 捨棄原因：外部包裝仍會碰觸 `ApiController` 非執行緒安全的 `HashMap` 且無法阻止 `m_secDefOptParamsReqMap`／`m_contractDetailsListMap` 洩漏；在 `ResilientApiController` 覆寫回呼可徹底隔離這兩個問題且完全不碰 `com/ib/`。
- **注意 `m_reqId` 分配**：`ResilientApiController` 繼承 `ApiController`，透過一個 `synchronized` helper 或存取既有 `REQ_ID_FIELD` 取得唯一 `reqId`，確保與 `super` 的其他請求不撞號。

### 2. 共用查詢快取與 in-flight 去重元件（`RedisQueryCoordinator`）
- **做法**：在 `com.avalok.ib.handler` 新增泛用協調器（例如 `RedisQueryCoordinator`），管理「規範化查詢鍵 → 10 分鐘快取條目」與「規範化查詢鍵 → 在途請求群組（含 `ibApiId` 與等待中的 `List<Long> reqIds`）」：
  - **快取命中**：直接呼叫 writer 寫入本次 `reqId` 的 Redis key（TTL 300s），回傳 `ibApiId = 0`。
  - **命中在途請求（single-flight）**：將本次 `reqId` 加入該查詢鍵的等待清單，不重複發送 IB 請求，回傳既有在途請求的 `ibApiId`（便於日誌追蹤）。
  - **新發起請求**：建立在途群組並呼叫 dispatcher 送出 IB 請求；若 dispatcher 回傳未連線或拋出異常，立即移除在途群組、寫 `"[]"` 給該 `reqId` 並回報錯誤。
  - **完成回呼**：`complete(cacheKey, jsonArrayString, cacheable)` 原子移除在途群組：
    - 僅當 `cacheable == true`（正常結束且結果非空）時才寫入 10 分鐘快取。
    - 將 `jsonArrayString` 寫入等待清單中每一個 `reqId` 對應的 Redis key（TTL 300s）。
  - **快取清理**：讀取時惰性剔除過期項，並設合理上限（例如 2,000 筆，超過時先清理過期項，仍超限則淘汰最舊項）避免長期運行記憶體無限成長。
  - **可測試性**：建構子提供 package-private 注入點（`LongSupplier clock` 與 `BiConsumer<Long, String> resultWriter`），正式路徑使用 `System::currentTimeMillis` 與 `Redis.setex`，單元測試不觸碰 `Redis`。
- **替代方案**：直接在 Redis 上用第二組快取 key 存查詢結果。
  - 捨棄原因：記憶體快取無額外 Redis RTT、不影響現有 Redis key 空間，且 in-flight dedup 本來就必須在 JVM 記憶體內同步協調。

### 3. 查詢鍵正規化規則
- **`FIND_SEC_DEF_OPT_PARAMS` 查詢鍵**：
  - 欄位：`underlyingSymbol.trim()`、`underlyingSecType.trim().toUpperCase()`、`underlyingConId`、`futFopExchange == null ? "" : futFopExchange.trim()`。
  - 校驗規則：`underlyingSymbol` 非空、`underlyingSecType` 僅允許 `STK` / `IND` / `FUT`、`underlyingConId > 0`。
- **`FIND_CONTRACTS_TO_REDIS` 查詢鍵**：
  - 由建構後的 `IBContract` 各比對欄位組成（`conid`, `symbol`, `secType`, `lastTradeDateOrContractMonth`, `strike`, `right`, `multiplier`, `exchange`, `primaryExch`, `currency`, `localSymbol`, `tradingClass`）；因 `IBContract` 已正規化 `multiplier`，`"100"` 與 `"100.0"` 會自然命中同一查詢鍵。
  - 若 `contract` JSON 缺失（`null`），立即寫 `"[]"` 並於 ACK 回報 `err`。
  - `FIND_CONTRACTS_TO_REDIS` 正常由 IB 回覆完成時，仍照既有流程寫入 `IBGateway:ReqIdContract:{id}` 並呼叫 `ContractDetailsHandler.contractDetails(list)` 更新單筆 `IBGateway:Contract:{shortName}` 快取與市場規則；快取命中時只寫 `IBGateway:ReqIdContract:{id}`（不重複寫單筆快取）。

### 4. `FIND_SEC_DEF_OPT_PARAMS` 輸出格式組裝（`SecDefOptParamsHandler`）
- 收到多筆 `securityDefinitionOptionalParameter(exchange, underlyingConId, tradingClass, multiplier, expirations, strikes)` 時累積至列表。
- 轉成 JSON Array 時每筆物件固定輸出：
  - `exchange`: `String`
  - `underlyingConId`: `int`
  - `tradingClass`: `String`
  - `multiplier`: `IBContract.normalizeMultiplier(multiplier)`
  - `expirations`: `List<String>`，由 `Set<String>` 排序（字典序升冪即 `YYYYMMDD` 時間序）
  - `strikes`: `List<Double>`，由 `Set<Double>` 數值升冪排序
- 結果寫入 `IBGateway:ReqIdSecDefOptParams:{id}`，TTL 300 秒。

### 5. 未連線、斷線與關機收尾
- **送出前未連線檢查**：統一在 `FIND_SEC_DEF_OPT_PARAMS` 與 `FIND_CONTRACTS_TO_REDIS` 指令入口先檢查 `isConnected()` 與 `_apiController.isClientConnected()`；未連線時不查快取，直接寫入 `"[]"` 至對應的 `IBGateway:ReqId*:{id}` 並於 ACK 回覆 `ibApiId: 0` 與 `err`，避免斷線狀態回傳過期資料或造成語意歧義。
- **斷線收尾**：在 `GatewayController._postDisconnected()` 呼叫 `_apiController.failAllPendingQueries()`，將該連線所有在途的 `FIND_CONTRACTS_TO_REDIS` 與 `FIND_SEC_DEF_OPT_PARAMS` 立即以非快取模式寫入 `"[]"`。
- **關機收尾**：在 `GatewayController` 既有的 `Runtime.getRuntime().addShutdownHook`（[GatewayController.java:64-69](file:///home/hin/Proj/ib_gateway/src/main/java/com/avalok/ib/GatewayController.java#L64-L69)）同樣呼叫 `_apiController.failAllPendingQueries()`。

## Risks / Trade-offs

- **[Risk] `FIND_CONTRACTS_TO_REDIS` 10 分鐘快取期間若盤中臨時新增期權履約價，最長延遲 10 分鐘才看得到** → Mitigation：下游已確認 5～10 分鐘 TTL 可接受，且 `FIND_SEC_DEF_OPT_PARAMS`／`FIND_CONTRACTS_TO_REDIS` 皆設為 10 分鐘並只快取非空結果；同時在 `RESET` 指令時清空兩個查詢快取，提供維運手動刷新逃生口。
- **[Risk] JVM 遭遇 `SIGKILL`（`kill -9`）時 shutdown hook 不會執行** → Mitigation：正常停止／重啟（`SIGTERM`）與 IB 斷線皆會觸發補寫 `"[]"`；`SIGKILL` 屬作業系統不可攔截訊號，仍由下游既有的 30 秒逾時兜底。
- **[Risk] 同一查詢條件併發時，第一筆與第二筆共用同一 `ibApiId` 的在途請求；若第一筆的 `reqId` 寫入 Redis 時發生例外，可能影響第二筆寫入** → Mitigation：遍歷等待清單寫入每個 `reqId` 時各自以 `try/catch` 保護，單筆寫入失敗不中斷其餘等待者。
- **[Risk] `ResilientApiController` 直接呼叫 `client().reqContractDetails` / `client().reqSecDefOptParams` 需要與 `ApiController.m_reqId` 同步** → Mitigation：統一透過 `IBApiController` 的 `synchronized` 方法分配 `m_reqId`（與 `REQ_ID_FIELD` 連動），避免任何 reqId 碰撞。
