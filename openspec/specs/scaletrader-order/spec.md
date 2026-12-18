# scaletrader-order Specification

## Purpose

支援透過 Redis `PLACE_ORDER` 指令向 IBKR 下達 ScaleTrader 演算法訂單，並支援透過 `EDIT_ORDER` 動態修改運行中 ScaleTrader 訂單的參數（包含價格、最大持倉、止盈偏移 PT 等），在訂單狀態回報（`RM:IBKR:{account}:order`、`open` 及 OMS 頻道）中完整反映 ScaleTrader 參數與狀態，使外部網格或演算法交易策略能夠精確控制分批建倉、動態鎖倉與多個止盈子單獨立管理。

## Requirements

### Requirement: ScaleTrader 訂單參數解析
系統 SHALL 在解析 `PLACE_ORDER` 委託 JSON 時，正確提取並設定 11 個 ScaleTrader 原生參數至底層 `com.ib.client.Order` 物件。

#### Scenario: 網格核心參數設定
- **WHEN** 委託 JSON 包含 `scaleInitLevelSize`、`scaleSubsLevelSize`、`scalePriceIncrement` 與 `scaleProfitOffset`
- **THEN** 底層委託物件 MUST 正確設定上述欄位數值，且該委託標記為待送出 (`toBePlaced = true`)

#### Scenario: 網格自動重設與進階參數設定
- **WHEN** 委託 JSON 包含 `scaleAutoReset`、`scaleInitPosition`、`scaleInitFillQty`、`scaleRandomPercent` 或 `scaleTable`
- **THEN** 底層委託物件 MUST 正確設定相應的布林值、整數或自訂階梯字串

#### Scenario: 缺省參數安全處理
- **WHEN** 委託 JSON 未包含任一 ScaleTrader 欄位
- **THEN** 系統 MUST 保持該欄位的原生預設值（例如數值型為 `MAX_VALUE`），且 MUST NOT 影響常規委託（如普通 LMT 或 STP 單）的正常下單

### Requirement: ScaleTrader 訂單狀態序列化 (toOMSJSON)
系統 SHALL 在產生 OMS 訂單狀態 JSON（`toOMSJSON()`）時，將生效中的 ScaleTrader 欄位序列化輸出；未設定的預设值（`Integer.MAX_VALUE`、`Double.MAX_VALUE`、`false` 或 `null`）MUST NOT 出現在輸出 JSON 中。

#### Scenario: 活躍 Scale 訂單回報
- **WHEN** 委託具有已生效的 `scaleInitLevelSize` 或 `scaleProfitOffset` 等非預設值
- **THEN** 產生的 JSON 鍵值對 MUST 包含對應的欄位與數值

#### Scenario: 常規訂單回報乾淨無污染
- **WHEN** 委託為未設定 ScaleTrader 參數的常規訂單
- **THEN** 產生的 JSON MUST NOT 包含任何 `scale*` 欄位

### Requirement: 衍生止盈子單唯一鍵位派生與母子層級關聯
系統 SHALL 在接收到由 ScaleTrader 或其他演算法派生之子單（`parentId != 0 || parentPermId != 0`）時，以母單原始 `orderRef` 與子單 `permId` 組成對外鍵 `${parentOrderRef}@${childPermId}`。此鍵用於 OMS、訂單快取與 `RM:IBKR:{account}:open`。送給 IBKR 的委託 `orderRef` MUST 維持券商原來的字串。`permId` 尚未大於 0 時，系統 MUST NOT 寫出該子單的對外鍵，也 MUST NOT 把該子單記在母單鍵上。

#### Scenario: 止盈子單唯一鍵位派生
- **WHEN** 系統收到關聯父單的衍生子單且其 `permId` 大於 0
- **THEN** 該子單對外的 `orderRef`、`client_oid` 與 `i` MUST 為 `${parentOrderRef}@${childPermId}`，且不得重複追加後綴
- **AND** 送給 IBKR 的委託 `orderRef` MUST 仍是母單原始 `orderRef`

#### Scenario: 多個止盈子單並存不衝突
- **WHEN** 同一個母單先後或同時派生多個具備不同 `permId` 的止盈子單
- **THEN** 各子單在 Redis 哈希表中 MUST 以各自的 `${parentOrderRef}@${childPermId}` 分別儲存，且母單記錄 MUST 保持完整

#### Scenario: 父子層級關聯欄位輸出
- **WHEN** 系統序列化衍生子單的 OMS JSON
- **THEN** JSON 內 MUST 包含 `parentId` 與非零的 `parentPermId`；策略端可由 `orderRef`（`${parentOrderRef}@${childPermId}`）直接解析母單標識符，故 JSON 內不重複輸出 `parentOrderRef`；常規非衍生訂單 MUST NOT 包含上述欄位

#### Scenario: permId 尚未取得
- **WHEN** 衍生子單的 `permId` 仍是 0
- **THEN** 系統 MUST NOT 寫出該子單的對外鍵，母單在 OMS、訂單快取與 `RM:IBKR:{account}:open` 的記錄 MUST 保持不變

#### Scenario: 子單送回 IBKR
- **WHEN** 系統把一張已有對外鍵的衍生子單送回 IBKR
- **THEN** 請求中的 `orderRef` MUST 是券商原來的字串，對外鍵 MUST 仍是 `${parentOrderRef}@${childPermId}`

### Requirement: ScaleTrader 訂單動態修改 (EDIT_ORDER / placeOrder)
系統 SHALL 支援透過 `EDIT_ORDER` 指令動態修改進行中（處於活動狀態）的 ScaleTrader 訂單參數。修改時系統 MUST 保留訂單既有的內部 `orderId` 與全局 `permId`，就地向 IBKR 底層送出修改請求，不得建立重複委託。

#### Scenario: 動態調整最大持倉與軟鎖倉
- **WHEN** 外部透過 `EDIT_ORDER` 傳入新的數量 `s`（`totalQuantity`），包含調整為更大持倉量或下調至當前已成交量實現軟鎖倉
- **THEN** 系統 MUST 將底層 `Order` 物件的 `totalQuantity` 更新為新數值，以原 `orderId` 呼叫 IBKR 修改介面，且修改成功後 OMS JSON 中的 `ttl_qty` 與 `remained_qty` 正確更新

#### Scenario: 動態調整止盈偏移量 (PT)
- **WHEN** 外部透過 `EDIT_ORDER` 傳入新的 `scaleProfitOffset` 數值
- **THEN** 系統 MUST 將底層 `Order` 物件的 `scaleProfitOffset` 更新為新數值，並送出修改，使後續生效之止盈單反映新的利潤空間，且 OMS JSON 正確反映更新後的 `scaleProfitOffset`

#### Scenario: 就地修改維持標識唯一性
- **WHEN** 系統執行 ScaleTrader 訂單修改
- **THEN** 該訂單的 `orderRef`、`client_oid`、`orderId` 與 `permId` MUST 保持不變，不得產生新訂單或覆蓋其他鍵位

### Requirement: 網關與策略完全解耦
系統 SHALL 將 ScaleTrader 參數直接映射至 IBKR 官方 API 欄位，網关層 MUST NOT 內建策略計算或網格狀態機。

#### Scenario: 參數只映射官方欄位
- **WHEN** 系統處理一筆帶有 ScaleTrader 參數的委託
- **THEN** 系統 MUST 把這些參數對到 IBKR 官方 API 欄位，且 MUST NOT 在閘道內計算網格或維護網格狀態

### Requirement: 重連先收訂單快照再要成交
重連後，系統 MUST 先要求未完成單與當日完結單。兩個結束信號都到了之後，系統 MUST 才要求當日成交，且這次連線只要求一次。系統 MUST NOT 在這兩個結束信號之前要求成交。`resetStatus()` MUST 清掉已要求的標記。OMS 初始化仍在未完成單結束時進行，MUST NOT 等成交結束。

風控對帳 MUST 等未完成單結束、當日完結單結束，以及這次成交回報結束，才處理殘留的 `open` field。手動 `REQ_EXECUTIONS` MUST NOT 觸發這次對帳。

無論是重連後的自動成交回報或手動 `REQ_EXECUTIONS`，已在快取或正在處理的訂單，成交 MUST 用該訂單的對外鍵。衍生子單的對外鍵是 `${parentOrderRef}@${childPermId}`。系統還沒有該訂單時，成交 MUST 使用成交訊息上的 `orderRef`。系統 MUST NOT 把這筆成交掛起，也 MUST NOT 為它另造鍵。

#### Scenario: 兩個訂單快照都結束才要成交
- **WHEN** 未完成單與當日完結單都已結束
- **THEN** 系統 MUST 要求當日成交，且這次連線只要求一次

#### Scenario: 只到其中一個訂單結束
- **WHEN** 只有未完成單結束，或只有當日完結單結束
- **THEN** 系統 MUST NOT 要求成交，也 MUST NOT 把殘留 `open` 推成 `removed`

#### Scenario: 成交回報尚未結束
- **WHEN** 兩個訂單快照都已結束，但這次成交回報尚未結束
- **THEN** 系統 MUST NOT 把殘留 `open` 推成 `removed`

#### Scenario: 成交回報結束後對帳
- **WHEN** 未完成單結束、當日完結單結束，且這次成交回報結束
- **THEN** 系統 MUST 用當日完結單與當日成交對殘留 `open`

#### Scenario: 訂單已在快取
- **WHEN** 一筆成交到達，且該 `permId` 的衍生子單已在快取或正在處理
- **THEN** 成交 MUST 以 `${parentOrderRef}@${childPermId}` 寫出

#### Scenario: 手動 REQ_EXECUTIONS 套用子單對外鍵且不觸發對帳
- **WHEN** 下游送出手動 `REQ_EXECUTIONS`，且回傳的成交對應的衍生子單已在訂單快取或正在處理中
- **THEN** 寫入 `TradeReport:{account}` 的成交 JSON 的 `orderRef` MUST 為 `${parentOrderRef}@${childPermId}`
- **AND** 這次手動請求結束時 MUST NOT 觸發風控重連對帳

#### Scenario: 即時成交先於子單
- **WHEN** 連線期間一筆成交先於該子單的 `openOrder` 到達
- **THEN** 該筆成交的 `orderRef` MUST 是成交訊息上的 `orderRef`
- **AND** 系統 MUST NOT 另造鍵，也 MUST NOT 把這筆成交掛起
