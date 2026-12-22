# Design

## Context

問題背景與實測證據見 [proposal.md](proposal.md)。既有程式與約束如下：
- **禁止修改 `src/main/java/com/ib/`**：Interactive Brokers 官方 API 程式碼不可更動，因此 `EOrderDecoder` 以 `readInt()` 將空字串解碼成 `0` 的行為必須在 `com.avalok.ib.*` 層面淨化處理。
- **Java 14 / JUnit 4 / 不載入 `Redis`**：編譯目標為 Java 14（不使用 `record`），單元測試須避免觸發 `com.bitex.util.Redis` 靜態初始化。
- **既有併發與鎖結構**：`GatewayController` 以 `mktDataSubLock` 保護 `_topTasks`、`_optionTopTasks`、`_depthTasks`、`_topShareHost`、`_depthShareHost`、`subDataTopKeyMap`、`subDataDepthKeyMap`、`apiIdReqDataMap`；`AllOrderHandler` 以 `OrderCache` 內的 `ConcurrentHashMap` 維護已確認訂單。

## Goals / Non-Goals

**Goals:**
- 消除多策略併發或重複 `SUB_TOP_MARK`／`SUB_ODBK_MARK` 時對同合約執行「取消再重開」造成的 TWS 延遲串流卡死。
- 讓 `handleSubscribeError`（`354`／`10089`）精準區分 top 與 depth 並正確更新 `SubState.ERROR`，使失敗後再次訂閱可重試，同時不誤傷另一通道。
- 徹底修正 `EDIT_ORDER` 因 `openOrder` 解碼零值欄位觸發 TWS `code:321` 的問題。
- 讓 `PLACE_ORDER` 後尚未收到 IB `openOrder` 前送來的 `CANCEL_ORDER` 能真正送出 `cancelOrder(orderId)`，且不引發 `NullPointerException` 或重複錯誤回調。

**Non-Goals:**
- 不修改 `src/main/java/com/ib/` 內任何官方 IB API 檔案。
- 不變更現有 `2104` 區域分區重訂、30ms pacing、或 5ms top 微聚合機制（`resubscribeOneTop`／`resubscribeOneOptionTop`／`resubscribeOneDepth` 仍執行必要的取消再重訂）。
- 不重構 `IBOrder` 以支援對 `com.ib.client.Order` 全部 120+ 欄位的深拷貝；不改變 `EDIT_ORDER` 需待訂單進入正式快取並處於活躍狀態的前提。
- 不對 IB Paper 端本身的撮合或延遲 Greeks 計算做補償性假資料推播。

## Decisions

### 1. 訂閱複用條件與權限失敗狀態隔離（`GatewayController`）

**決策**：
- 在 `subscribeTopDataAndMarkHost(contract, hostName)` 的 `synchronized (mktDataSubLock)` 區塊內，加入 `hostName` 前先檢查是否可複用：
  - `hasActiveTask`：若為 `OPT`/`FOP` 則檢查 `_optionTopTasks.containsKey(jobKey)`，否則檢查 `_topTasks.containsKey(jobKey)`。
  - `SubData existing = subDataTopKeyMap.get(jobKey)`，條件為 `hasActiveTask && existing != null && existing.state == SubState.SUCCESS`。
  - 若符合條件：將 `hostName` 加入 `shareHostSet(_topShareHost, jobKey)`，確保 `cacheSubKey(CACHE_SUB_TOP_KEY, jobKey, "1")`（冪等保護，維持既有行為），記錄精簡日誌後直接回傳 `existing.apiId`，**不呼叫** `unsubscribeTopData` 與 `subscribeTopData`。
  - 若不符合條件（首次訂閱、或先前因 `354`/`10089` 變成 `SubState.ERROR`、或無活躍任務）：維持原本流程（`unsubscribeTopData` → `subscribeTopData` → `cacheSubKey("1")` → 更新 `apiIdReqDataMap` 與 `subDataTopKeyMap` 為 `SubState.SUCCESS`）。
- `subscribeDepthDataAndMarkHost(contract, hostName)` 採用完全對稱的複用判斷（檢查 `_depthTasks.containsKey(jobKey)` 與 `subDataDepthKeyMap.get(jobKey).state == SubState.SUCCESS`）。
- 修正 `handleSubscribeError(int id)`：
  - 取得 `ReqData reqData = apiIdReqDataMap.get(id)` 後，分別檢查 `SubData depthData = subDataDepthKeyMap.get(key)` 是否滿足 `depthData != null && depthData.apiId == id`，以及 `SubData topData = subDataTopKeyMap.get(key)` 是否滿足 `topData != null && topData.apiId == id`。
  - 僅對 `apiId == id` 命中的通道寫入 `ErrorFlag = "2"`、更新為 `new SubData(id, SubState.ERROR)`，並從該通道的 shareHost 集合移除 `hostName`。

**替代方案考量**：
- *方案 B：只在「新 `hostName` 不在 `_topShareHost` 中」時複用，同一 `hostName` 重複送則重開。*
  - 捨棄原因：若同一策略重啟或定期同步重送 `SUB_TOP_MARK`，仍會對正在被其他策略共用的合約執行 cancel+reopen，再次誘發 TWS 延遲串流卡死。若策略端確實想強制重置，標準操作是先 `UNSUB_TOP_MARK` 再 `SUB_TOP_MARK`。

### 2. `EDIT_ORDER` 淨化解碼欄位（`IBOrder.sanitizeForModify()`）

**決策**：
- 在 `IBOrder` 新增 package-private／public 方法 `sanitizeForModify()`，於 `GatewayController.editOrder()` 呼叫 `ibOrder.setParams(changeInfo)` 之後、`placeOrder(ibOrder)` 之前執行：
  - 若 `order.orderType() != OrderType.VOL`：
    - `order.volatilityType(Integer.MAX_VALUE)`
    - `order.referencePriceType(Integer.MAX_VALUE)`
  - 若 `order.duration() == 0`：
    - `order.duration(Integer.MAX_VALUE)`
- `IBOrder.sanitizeForModify()` 為純記憶體邏輯，不依賴 `Redis` 或 `GatewayController`，便於單元測試直接驗證 `LMT`、`VOL`、正數 `duration` 等案例。

**替代方案考量**：
- *方案 B：直接修改 `src/main/java/com/ib/client/EOrderDecoder.java` 將 `readInt()` 改為 `readIntMax()`。*
  - 捨棄原因：違反 `AGENTS.md` 不可修改 `src/main/java/com/ib/` 官方程式碼的硬性約束，且未來升級 IB API 時容易覆蓋遺失。
- *方案 C：在 `IBOrder(Contract, Order, OrderState)` 建構時就全域修改 `Order` 欄位。*
  - 捨棄原因：在 `editOrder` 明確淨化影響面最小，不影響純讀取路徑（如 `RmOrderFeed` 或 `toOMSJSON`），且即使 `Order` 物件在 `SingleOrderHandler.orderState()` 被 IB 新回傳的 `Order` 替換，每次 `editOrder` 都能保證淨化到位。

### 3. 待確認委託索引與 `CANCEL_ORDER` 支援（`AllOrderHandler` + `GatewayController` + `IBOrder`）

**決策**：
- 在 `AllOrderHandler` 新增獨立的 `ConcurrentHashMap<String, IBOrder> _pendingSubmittedByOMSId = new ConcurrentHashMap<>()`，不混入 `_allOrders`：
  - `registerSubmittedOrder(IBOrder o)`：若 `o != null && o.omsClientOID() != null && o.orderId() != 0`，以 `o.omsClientOID()` 為鍵存入 `_pendingSubmittedByOMSId`。
  - `pendingOrderByOMSId(String id)`：查詢 `_pendingSubmittedByOMSId.get(id)`。
  - 在 `writeToCacheAndOMS(IBOrder o)` 寫入 `_allOrders` 時，同時依 `o.omsClientOID()` 移除 `_pendingSubmittedByOMSId` 中對應項目（僅當其為同一筆或已由 IB 確認）。
  - 在 `resetStatus()` 中呼叫 `_pendingSubmittedByOMSId.clear()`。
- 在 `GatewayController.placeOrder(IBOrder order)`：
  - 呼叫 `_apiController.placeOrModifyOrder(...)` 之後，由於 `ApiController.placeOrModifyOrder` 會同步為 `orderId == 0` 的新單分配遞增 `orderId`，若此時 `order.orderId() != 0` 且 `order.toBePlaced`（新下單，非 `editOrder` 重送已確認單），呼叫 `orderCacheHandler.registerSubmittedOrder(order)`。
- 在 `GatewayController.cancelOrder(String omsId)`：
  - 先查 `orderCacheHandler.orderByOMSId(omsId)`；若為 `null`，改查 `orderCacheHandler.pendingOrderByOMSId(omsId)`。
  - 若命中的是**已確認單**：維持原本行為呼叫 `_apiController.cancelOrder(order.orderId(), new SingleOrderHandler(this, orderCacheHandler, order))`。
  - 若命中的是**待確認單**：因為 `placeOrder` 已在 `ApiController.m_orderHandlers` 註冊了該 `orderId` 的 `SingleOrderHandler`，呼叫 `_apiController.cancelOrder(order.orderId(), null)` 即可送出撤單且避免同一筆錯誤被兩個 `SingleOrderHandler` 重複處理。
- 在 `IBOrder.toOMSJSON()`：
  - 防護 `orderState == null`：`status` 在 `extStatus == null` 時若 `orderState == null` 則輸出 `"Unknown"`；`commission` 在 `orderState == null || orderState.commissionAndFees() == Double.MAX_VALUE` 時輸出 `0`。
  - 防護 `order.filledQuantity() == null || !order.filledQuantity().isValid()`，避免未經 `openOrder` 初始化的 `Order` 在極端情況下拋例外。

**替代方案考量**：
- *方案 B：在 `placeOrder` 直接把未確認單塞進 `_allOrders`。*
  - 捨棄原因：`_allOrders.orders()` 會在 `initOMS()` 被遍歷寫入 Redis OMS，且 `editOrder()` 查 `_allOrders` 會對尚未收到 `openOrder` 的單誤判；獨立 `_pendingSubmittedByOMSId` 邊界最乾淨。

## Risks / Trade-offs

- **[風險] 若某合約已因非權限原因陷入 TWS 靜默，下游單純重發 `SUB_TOP_MARK` 將複用原訂閱而非重開** → 緩解：下游若需強制重置，應依標準流程先送 `UNSUB_TOP_MARK` 再送 `SUB_TOP_MARK`（最後一個訂閱者退訂後會移除活躍任務，再訂閱即可重開）；此外本變更本身即消除導致 TWS 靜默的主因（多 bot 併發 cancel+reopen）。
- **[風險] 若 IB 確實從未回報某筆 `PLACE_ORDER`（例如連線瞬間遺失且沒斷線重連），`_pendingSubmittedByOMSId` 可能保留少量條目** → 緩解：單一連線內訂單總數有限，且每次重連 `resetStatus()` 會清空 `_pendingSubmittedByOMSId`，記憶體開銷可忽略。
- **[風險] `GatewayController.editOrder()` 仍先對快取 `ibOrder` 呼叫 `setParams(changeInfo)`，若因其他業務錯誤（如價格越界）被 IB 拒改，記憶體內 `lmtPrice` 在下次 `openOrder` 到達前會暫顯示改價後數值** → 緩解：不影響 Redis OMS（被拒時不寫 OMS，原單維持 IB 端價位），且避免手工複製 `Order` 120+ 欄位帶來漏欄風險。

## Migration Plan

1. 本變更僅涉及 Gateway 內部邏輯，無 Redis schema 或指令協議變動，可直接建置部署並重啟 `mkdata_gateway`（及相關 Gateway 實例）。
2. 若部署後出現未預期行為，可直接回退至前一版本 commit，無資料遷移成本。
