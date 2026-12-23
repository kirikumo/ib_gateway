# Spec Delta

## MODIFIED Requirements

### Requirement: 價格與明細未齊
`price` 為 `null` 表示沒有可用來乘數量的價格。`LMT` MUST 用 `lmtPrice`。`MKT`、`TRAIL`、`TRAIL LIMIT` 的 `price` MUST 是 `null`。`TRAIL` MUST NOT 把 `auxPrice`、`trailingPercent`、`trailStopPrice` 寫進 `price`。`TRAIL LIMIT` MUST NOT 把 `lmtPrice`、`lmtPriceOffset`、`auxPrice`、`trailStopPrice` 寫進 `price`。這兩個 `orderType` MUST 保持 IB 大寫原文，MUST NOT 併成同一個字。`STP` MUST 用觸發價。`STP LMT` 與 `LOC` MUST 用限價，沒有限價則 `null`。其餘未列出的類型 MUST 為 `null`。`BAG` 有整組淨限價就寫該淨價，可以是負數，沒有才 `null`。回呼裡未設定的 `0` MUST 寫成 `null`。

明細未齊時系統 MUST 仍寫入並推送。股票與 `CASH` 能組成 `{currency}-{symbol}` 就寫 `pair`，MUST NOT 等待主上市地。主上市地未知或只是 `SMART` 時，訂單的 `exchange` MUST 是 `null`。期貨沒有主上市地時 MUST 用合約交易所。期貨與期權的 `lastTradeDate` 還不是 8 碼時，`pair` MUST 是 `null`；日期 MUST 用 `lastTradeDate`，MUST NOT 用 `realExpirationDate`。補齊後 MUST 用同一個 `orderRef` 再推一筆，且 `updateTimeMs` 更大。股票乘數沒給 MUST 寫 `1`。其他類型沒給 MUST 寫 `null`。期貨與期權的 pair MUST 含 `@乘數`，即使乘數是 1。`strike` MUST 至少一位小數且保留有效小數位（去除多餘尾零、不四捨五入截斷，整數寫 `.0`）。`qty` 與 `filledQty` MUST 保留 IB 的小數。

#### Scenario: 追蹤單沒有可乘價格
- **WHEN** `orderType` 是 `TRAIL` 或 `TRAIL LIMIT`
- **THEN** 推送的 `price` MUST 是 JSON `null`，且 `orderType` MUST 分別是這兩個原文

#### Scenario: 期貨日期未齊
- **WHEN** 期貨單的 `lastTradeDate` 還不是 8 碼
- **THEN** 系統 MUST 仍推送該單，且 `pair` MUST 是 `null`

#### Scenario: 未列出的其他類型回 null
- **WHEN** 非 `BAG` 單的 `orderType` 不在 `LMT`、`STP LMT`、`LOC`、`STP` 白名單內（例如 `LIT` 或 `REL`），即使帶有 `lmtPrice`
- **THEN** 推送的 `price` MUST 是 JSON `null`

#### Scenario: 期權兩位小數行權價不四捨五入
- **WHEN** 期權合約的 `strike` 為 `100.25`（或整數 `150.0`）
- **THEN** `pair` 中的行權價 MUST 為 `100.25`（整數則為 `150.0`），MUST NOT 被四捨五入成 `100.3`
