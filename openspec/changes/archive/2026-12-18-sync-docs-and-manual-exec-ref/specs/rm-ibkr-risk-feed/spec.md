# Spec Delta

## MODIFIED Requirements

### Requirement: 價格與明細未齊
`price` 為 `null` 表示沒有可用來乘數量的價格。`LMT` MUST 用 `lmtPrice`。`MKT`、`TRAIL`、`TRAIL LIMIT` 的 `price` MUST 是 `null`。`TRAIL` MUST NOT 把 `auxPrice`、`trailingPercent`、`trailStopPrice` 寫進 `price`。`TRAIL LIMIT` MUST NOT 把 `lmtPrice`、`lmtPriceOffset`、`auxPrice`、`trailStopPrice` 寫進 `price`。這兩個 `orderType` MUST 保持 IB 大寫原文，MUST NOT 併成同一個字。`STP` MUST 用觸發價。`STP LMT` 與 `LOC` MUST 用限價，沒有限價則 `null`。其餘未列出的類型 MUST 為 `null`。`BAG` 有整組淨限價就寫該淨價，可以是負數，沒有才 `null`。回呼裡未設定的 `0` MUST 寫成 `null`。

明細未齊時系統 MUST 仍寫入並推送。股票與 `CASH` 能組成 `{currency}-{symbol}` 就寫 `pair`，MUST NOT 等待主上市地。主上市地未知或只是 `SMART` 時，訂單的 `exchange` MUST 是 `null`。期貨沒有主上市地時 MUST 用合約交易所。期貨與期權的 `lastTradeDate` 還不是 8 碼時，`pair` MUST 是 `null`；日期 MUST 用 `lastTradeDate`，MUST NOT 用 `realExpirationDate`。補齊後 MUST 用同一個 `orderRef` 再推一筆，且 `updateTimeMs` 更大。股票乘數沒給 MUST 寫 `1`。其他類型沒給 MUST 寫 `null`。期貨與期權的 pair MUST 含 `@乘數`，即使乘數是 1。`strike` MUST 固定一位小數。`qty` 與 `filledQty` MUST 保留 IB 的小數。

#### Scenario: 追蹤單沒有可乘價格
- **WHEN** `orderType` 是 `TRAIL` 或 `TRAIL LIMIT`
- **THEN** 推送的 `price` MUST 是 JSON `null`，且 `orderType` MUST 分別是這兩個原文

#### Scenario: 期貨日期未齊
- **WHEN** 期貨單的 `lastTradeDate` 還不是 8 碼
- **THEN** 系統 MUST 仍推送該單，且 `pair` MUST 是 `null`

#### Scenario: 未列出的其他類型回 null
- **WHEN** 非 `BAG` 單的 `orderType` 不在 `LMT`、`STP LMT`、`LOC`、`STP` 白名單內（例如 `LIT` 或 `REL`），即使帶有 `lmtPrice`
- **THEN** 推送的 `price` MUST 是 JSON `null`

### Requirement: 重連對帳
重連後，系統 MUST 等未完成單快照結束、當日完結單結束，且這次當日成交回報結束，才處理仍留在 `open`、但新的未完成單快照裡已經沒有的 `orderRef`。完結單請求 MUST 包含 TWS 送出的單。完結單與成交回報都只涵蓋當日；成交回報只涵蓋當日午夜之後。

對得上當日完結單 `Filled` 時 MUST 推 `filled`：`filledQty` 優先用完結單，其次當日成交累計，再其次刪除前的值；`avgPrice` 用成交回報均價，沒有則 `null` 而不是 `0`；`remainedQty` 為 0。對得上 `Cancelled` 或 `ApiCancelled`（含零成交撤銷）時 MUST 推 `cancelled`。對得上 `Rejected` 時 MUST 推 `rejected`。兩者的 `remainedQty` 都是 0。對不上完結單但對得上當日成交回報時 MUST 推 `filled`，`filledQty` 用當日成交累計、`avgPrice` 用成交回報均價（沒有則 `null`）、`remainedQty` 為 0。都對不上時 MUST 推 `removed`，並帶上刪除前最後一次的欄位，當時是 `null` 的仍是 `null`。`removed` 的 `filledQty` MUST 是斷線前最後看到的量。重連對帳 MUST 先推送再刪除 hash。從未寫入該 hash 的完結單 MUST NOT 因此被補推。

#### Scenario: 完結單尚未到齊
- **WHEN** 未完成單快照已結束，但當日完結單尚未結束
- **THEN** 系統 MUST NOT 把仍留在 `open` 的單推成 `removed`

#### Scenario: 成交回報尚未結束
- **WHEN** 未完成單與當日完結單都已結束，但這次當日成交回報尚未結束
- **THEN** 系統 MUST NOT 把仍留在 `open` 的單推成 `removed`

#### Scenario: 當日拒絕
- **WHEN** 對帳時該單不在新的未完成單快照，且當日完結單狀態是 `Rejected`
- **THEN** 系統 MUST 先推送 `rejected`，再刪除該 field

#### Scenario: 對不上完結單但對得上當日成交
- **WHEN** 對帳時該單不在新的未完成單快照與當日完結單，但對得上當日成交回報
- **THEN** 系統 MUST 先推送 `filled`（`remainedQty` 為 0、`filledQty` 用成交累計、`avgPrice` 用成交均價），再刪除該 field

#### Scenario: 跨日斷線
- **WHEN** 斷線跨過午夜，該單既不在當日完結單也不在當日成交回報
- **THEN** 系統 MUST 推送 `removed`，且 MUST NOT 另查更早的歷史
