# Proposal

## Why

2026-12-21 至 2026-12-22 美股交易時段實測發現三個影響交易穩定性的 Gateway 缺陷：
1. 多支策略在數十至數百毫秒內同時對同一合約送出 `SUB_TOP_MARK` 時，`GatewayController` 無條件先取消既有訂閱再同毫秒重訂，觸發 TWS 延遲行情切換異常（僅回 `10090` 與 `tickReqParams`，永遠不回 `marketDataType(3)` 與 `10167`），導致 4 檔 SPXW 選擇權在 `SubTop = "1"` 狀態下長達 6 小時完全無盤口與 Greeks 推播。
2. 對已上簿的常規限價單送出 `EDIT_ORDER` 時，IB `EOrderDecoder` 在解碼 `openOrder` 時會將空的 `volatilityType`、`referencePriceType`、`duration` 轉成 `0`（而非未設定哨兵值 `Integer.MAX_VALUE`）；Gateway 直接拿快取 `Order` 重送 `placeOrModifyOrder`，導致全部 8 次改價 100% 被 TWS 以 `code:321`（`Volatility Type must be 1 or 2 for VOL orders`）拒絕。
3. `PLACE_ORDER` 送出後若 IB Paper 端延遲回報 `openOrder`（實測達 12 秒），期間下游送出的 `CANCEL_ORDER` 因 `AllOrderHandler` 尚未收錄該單而直接中止（`ibApiId 0`），無法真正向 IB 送出撤單請求。

## What Changes

- **複用既有活躍行情訂閱**：`subscribeTopDataAndMarkHost` 與 `subscribeDepthDataAndMarkHost` 在該合約已有活躍且非權限失敗狀態的訂閱時，僅將 `botId` 加入訂閱者集合並回傳既有請求 ID，不再向 IB 送出無謂的 `cancel` + 同毫秒重訂；同時在 `handleSubscribeError` 精準比對 `apiId` 並將該訂閱標記為失敗狀態，確保收到 `354` / `10089` 後再次 `SUB_TOP_MARK` / `SUB_ODBK_MARK` 仍可重新向 IB 嘗試訂閱。
- **修正 `EDIT_ORDER` 解碼欄位污染（`code:321`）**：在送出修改請求前淨化自 `openOrder` 解碼出的 `Order` 欄位——對非 `VOL` 訂單將 `volatilityType` 與 `referencePriceType` 還原為 `Integer.MAX_VALUE`，並將無效的 `duration == 0` 還原為 `Integer.MAX_VALUE`；不修改 `src/main/java/com/ib/` 官方程式碼。
- **支援尚未收到 `openOrder` 前的 `CANCEL_ORDER`**：`placeOrder` 送出新單取得 IB API 分配的 `orderId` 後，於獨立的待確認映射表登記 `omsClientOID -> IBOrder`（不提前寫入 Redis OMS）；在 IB 首次 `openOrder`／`orderStatus` 到達前收到 `CANCEL_ORDER` 時，可查得該 `orderId` 並向 IB 送出撤單，同時防護 `IBOrder.toOMSJSON()` 在 `orderState == null` 時不發生 `NullPointerException`。

## Capabilities

### New Capabilities
- `order-edit-cancel`: 定義一般委託透過 `EDIT_ORDER` 修改時的欄位淨化規範（避免 IB `openOrder` 解碼零值觸發 `code:321`），以及 `PLACE_ORDER` 後尚未收到 `openOrder` 前透過 `CANCEL_ORDER` 撤單的待確認索引與生命週期清理規範。

### Modified Capabilities
- `market-data-subscription`: 新增多訂閱者或重複 `SUB_TOP_MARK` / `SUB_ODBK_MARK` 複用既有活躍訂閱的規範，以及 `354` / `10089` 權限失敗後精準對應訂閱通道並允許後續重新訂閱的行為。

## Impact

- 受影響程式碼：
  - `src/main/java/com/avalok/ib/GatewayController.java`（`subscribeTopDataAndMarkHost`、`subscribeDepthDataAndMarkHost`、`handleSubscribeError`、`placeOrder`、`cancelOrder`、`editOrder`）
  - `src/main/java/com/avalok/ib/IBOrder.java`（新增 `sanitizeForModify()` 與 `toOMSJSON()` 空值防護）
  - `src/main/java/com/avalok/ib/handler/AllOrderHandler.java`（待確認委託登記、查詢與清理）
- 不修改 `src/main/java/com/ib/` 官方 IB API 程式碼。
- 不變更既有 Redis 指令格式、頻道名稱或 OMS 鍵名結構；對下游完全向後相容。
