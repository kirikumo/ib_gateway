# order-edit-cancel Specification

## Purpose

定義一般委託透過 `EDIT_ORDER` 修改時的欄位淨化規範，以及 `PLACE_ORDER` 送出後尚未收到 IB `openOrder` 回報前的 `CANCEL_ORDER` 撤單與安全回報行為。

## Requirements

### Requirement: EDIT_ORDER 送出前淨化 IB 解碼的未設定數值欄位
透過 `EDIT_ORDER` 修改已上簿訂單時，系統在向 IB 送出修改請求前 SHALL 淨化 IB `openOrder` 解碼造成的零值污染：對非 `VOL` 類型訂單，系統 MUST 將 `volatilityType` 與 `referencePriceType` 重設為未設定值（`Integer.MAX_VALUE`）；對所有訂單，若 `duration` 為 `0`，系統 MUST 將其重設為 `Integer.MAX_VALUE`。對 `VOL` 類型訂單的合法 `volatilityType`／`referencePriceType` 與任意訂單的正數 `duration`，系統 MUST 保留原值。

#### Scenario: 修改已上簿 LMT 訂單時清除解碼出的零值欄位避免 321 拒單
- **WHEN** 一筆已上簿的 `LMT` 訂單由 IB `openOrder` 解碼後其 `volatilityType`、`referencePriceType` 或 `duration` 為 `0`，下游送出 `EDIT_ORDER` 修改價格或數量
- **THEN** 系統在呼叫 IB 修改介面前 MUST 將上述三個欄位重設為 `Integer.MAX_VALUE`，不得將無效的 `0` 送給 IB

#### Scenario: 修改 VOL 訂單時保留合法的 volatilityType 與 referencePriceType
- **WHEN** 一筆已上簿的 `VOL` 訂單具有合法的 `volatilityType`（`1` 或 `2`）與 `referencePriceType`（`1` 或 `2`），下游送出 `EDIT_ORDER`
- **THEN** 系統 MUST 保留該訂單原本的 `volatilityType` 與 `referencePriceType` 數值

#### Scenario: 修改具正數 duration 的訂單時保留原值
- **WHEN** 一筆已上簿訂單具有大於 `0` 的 `duration`，下游送出 `EDIT_ORDER`
- **THEN** 系統 MUST 保留該訂單原本的 `duration` 數值

### Requirement: PLACE_ORDER 後尚未收到 openOrder 前支援 CANCEL_ORDER 撤單
`PLACE_ORDER` 送出並由 IB API 分配非零 `orderId` 後，系統 SHALL 在獨立待確認表中依 `omsClientOID` 記錄該委託，且 MUST NOT 在收到 IB 回報前提前寫入 Redis OMS。若 IB 尚未回傳 `openOrder` 前收到 `CANCEL_ORDER`，系統 SHALL 由待確認表取得該 `orderId` 並向 IB 送出撤單請求。當該委託收到 IB `orderStatus` 或連線重置時，待確認記錄 MUST 被清除；若在 `openOrder` 到達前收到 `201`／`202`／`10147`／`10148`／`10198` 錯誤，OMS 序列化 MUST 安全處理空的 `orderState` 不得拋出例外。

#### Scenario: IB 延遲未回 openOrder 時送出 CANCEL_ORDER 仍確實向 IB 撤單
- **WHEN** 下游送出 `PLACE_ORDER` 後 IB 尚未回傳 `openOrder`，下游接著以該筆 `orderRef` 送出 `CANCEL_ORDER`
- **THEN** 系統 MUST 查得該筆已分配的 `orderId` 並向 IB 送出 `cancelOrder` 請求，不得因 `orderCache` 尚未建檔而直接中止回傳 `ibApiId 0`

#### Scenario: 待確認委託不提前寫入 Redis OMS 且不允許尚未上簿時改單
- **WHEN** `PLACE_ORDER` 剛送出且 IB 尚未回傳任何 `openOrder`／`orderStatus`
- **THEN** 系統 MUST NOT 寫入 Redis OMS 鍵或推送 `O_channel`；若此時收到 `EDIT_ORDER`，系統 MUST 維持原本行為拒絕改單

#### Scenario: IB 回報或連線重置後清除待確認記錄
- **WHEN** 該委託已收到 IB `orderStatus` 進入正式訂單快取，或閘道斷線重置訂單狀態
- **THEN** 待確認表中的對應記錄 MUST 被移除，避免殘留過期 `orderId`

#### Scenario: openOrder 到達前收到錯誤回調時安全序列化
- **WHEN** 某委託尚未收到 `openOrder`（`orderState` 為 `null`）就先收到 IB `201`、`202`、`10147`、`10148` 或 `10198` 錯誤
- **THEN** 系統在產生 OMS JSON 時 MUST 以 `extStatus` 與預設手續費 `0` 安全序列化，不得因 `orderState` 為 `null` 拋出 `NullPointerException`
