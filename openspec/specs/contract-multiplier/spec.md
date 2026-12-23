# contract-multiplier Specification

## Purpose

定義閘道內部合約物件在所有建立、複製、序列化、組成 `pair` 與比對路徑中的乘數（`multiplier`）正規化規則，確保與風控鍵 `RM:IBKR` 的去尾零格式保持一致。

## Requirements

### Requirement: 合約乘數統一去除小數尾零並以純數字字串表示
系統 SHALL 在合約設定、建構或複製 `multiplier` 時去除數值小數尾零，並以不含科學記號的純數字字串儲存（例如 `"100.0"` 轉為 `"100"`、`"50.0"` 轉為 `"50"`、`"0.10"` 轉為 `"0.1"`、`"1.0"` 轉為 `"1"`）。輸入為 `null` 時 MUST 保留 `null`，空白字串 MUST 保留空字串，非合法數字字串 MUST 保留去前後空白後的原字串。

#### Scenario: 整數浮點乘數去除尾零
- **WHEN** 來自 IB Protobuf 或下游 JSON 的合約帶有 `multiplier` 為 `"100.0"` 或 `"50.0"`
- **THEN** 該合約的 `multiplier` MUST 正規化為 `"100"` 或 `"50"`，且 MUST NOT 轉成科學記號（如 `"1E+2"`）

#### Scenario: 小數乘數僅去除多餘尾零
- **WHEN** 合約帶有 `multiplier` 為 `"0.10"` 或 `"0.050"`
- **THEN** 該合約的 `multiplier` MUST 正規化為 `"0.1"` 或 `"0.05"`

#### Scenario: 空值與空字串維持原語意
- **WHEN** 合約的 `multiplier` 為 `null` 或 `""`（或僅含空白）
- **THEN** `null` MUST 維持 `null`，空白字串 MUST 正規化為 `""`

### Requirement: 合約 pair、JSON 輸出與合約比對皆使用正規化後乘數
系統 SHALL 使合約的 `pair`、Redis 鍵名（含行情、OMS、訂閱旗標與合約快取）、序列化 JSON 的 `multiplier` 欄位，以及合約相等性與詳情比對皆使用正規化後的乘數字串。僅差尾零（如 `"100"` 與 `"100.0"`）的同一合約 MUST 視為相等並命中既有快取。期貨乘數為 `1` 時省略 `@1` 與選擇權 `strike` 既有格式 MUST 維持不變。

#### Scenario: 選擇權與期貨 pair 與 JSON 輸出不帶多餘小數零
- **WHEN** IB 回傳 `OPT`（`multiplier="100.0"`）或 `FUT`（`multiplier="50.0"`）合約詳情
- **THEN** 產出的 `pair` MUST 包含 `@100` 或 `@50`（不含 `.0`），且合約 JSON 的 `multiplier` 欄位 MUST 為 `"100"` 或 `"50"`

#### Scenario: 傳入帶尾零與不帶尾零乘數的請求皆可命中快取
- **WHEN** 快取中已存有正規化乘數 `"100"` 的合約，下游請求傳入 `"multiplier": "100.0"` 或 `"multiplier": "100"`
- **THEN** 兩者建構後的合約 MUST 視為相等並成功匹配該筆合約快取

#### Scenario: 期貨乘數為 1.0 仍依既有規則省略乘數段
- **WHEN** 期貨合約的 `multiplier` 為 `"1.0"`
- **THEN** 其 `multiplier` 正規化為 `"1"`，且產出的 `pair` MUST 維持既有規則省略 `@1`
