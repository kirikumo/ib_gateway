# secdef-opt-params Specification

## Purpose

提供不觸發 IBKR `reqContractDetails` 60 秒期權鏈節流的期權參數探索能力，讓下游先查詢指定底層標的（股票、指數、期貨）的所有可用到期日、行使價與交易類別，再以精準合約條件查詢完整合約詳情。

## Requirements

### Requirement: 透過 FIND_SEC_DEF_OPT_PARAMS 查詢底層標的的期權參數
系統 SHALL 透過 `IBGateway:{gateway}:CMD` 接收 `cmd` 為 `FIND_SEC_DEF_OPT_PARAMS` 的指令，接受 `id`、`underlyingSymbol`、`underlyingSecType`（`STK`、`IND` 或 `FUT`）、`underlyingConId`（正整數）與選填的 `futFopExchange`（未填或為 `null` 時視同空字串 `""`），並向 IB 送出 `reqSecDefOptParams`。收到全部回覆後，系統 MUST 將結果以 JSON 陣列寫入 `IBGateway:ReqIdSecDefOptParams:{id}`，TTL 為 300 秒。

#### Scenario: 查詢股票、指數或期貨期權參數
- **WHEN** 下游送出 `FIND_SEC_DEF_OPT_PARAMS`，帶入有效的 `underlyingSymbol`、`underlyingSecType`（`STK`、`IND` 或 `FUT`）、正整數 `underlyingConId`，以及 `futFopExchange`（股票／指數留空，期貨可填交易所或留空）
- **THEN** 系統 MUST 向 IB 查詢該底層標的的期權參數，並在 IB 回覆結束後將所有結果寫入 `IBGateway:ReqIdSecDefOptParams:{id}`（TTL 300 秒）

#### Scenario: 保留所有交易所與交易類別組合並正規化輸出
- **WHEN** IB 對同一底層標的回傳多組 `(exchange, tradingClass, multiplier)`（例如 `SPX` 與 `SPXW`，或多個交易所）
- **THEN** 寫入 `IBGateway:ReqIdSecDefOptParams:{id}` 的 JSON 陣列 MUST 保留所有回傳項目，每筆 MUST 包含 `exchange`、`underlyingConId`、`tradingClass`、`multiplier`、`expirations`、`strikes`；其中 `expirations` MUST 依 `YYYYMMDD` 升冪排序、`strikes` MUST 依數值升冪排序、`multiplier` MUST 去除多餘小數尾零（例如 `"100.0"` 轉為 `"100"`）

### Requirement: 參數校驗與未連線、錯誤或斷線時的立即收尾
系統 SHALL 在 `FIND_SEC_DEF_OPT_PARAMS` 參數不合法、Gateway 尚未連線、TWS 回報該請求錯誤，或查詢在途時 Gateway 斷線／正常關機的情況下，立即寫入空陣列 `"[]"` 至 `IBGateway:ReqIdSecDefOptParams:{id}`（TTL 300 秒），避免呼叫端持續輪詢至逾時。參數不合法或未連線時，系統 MUST 同時於 ACK 頻道回覆 `ibApiId: 0` 與非空 `err`。

#### Scenario: 缺少必填欄位或 underlyingSecType 不合法
- **WHEN** 下游送出 `FIND_SEC_DEF_OPT_PARAMS` 但缺少 `underlyingSymbol`、`underlyingConId` 非正整數，或 `underlyingSecType` 不是 `STK`、`IND`、`FUT`（例如誤填 `OPT` 或 `FOP`）
- **THEN** 系統 MUST NOT 向 IB 送出請求，MUST 立即寫入 `"[]"` 至 `IBGateway:ReqIdSecDefOptParams:{id}`，並於 ACK 頻道回覆 `ibApiId: 0` 與錯誤訊息 `err`

#### Scenario: 送出指令時 Gateway 未連線
- **WHEN** Gateway 尚未與 IB 建立連線時收到 `FIND_SEC_DEF_OPT_PARAMS`
- **THEN** 系統 MUST 立即寫入 `"[]"` 至 `IBGateway:ReqIdSecDefOptParams:{id}`，並於 ACK 頻道回覆 `ibApiId: 0` 與未連線錯誤訊息 `err`

#### Scenario: TWS 回報該請求錯誤
- **WHEN** 已向 IB 送出 `reqSecDefOptParams`，而 TWS 回報對應 `reqId` 的錯誤訊息
- **THEN** 系統 MUST 立即結束該在途請求並寫入 `"[]"` 至 `IBGateway:ReqIdSecDefOptParams:{id}`

#### Scenario: 查詢在途時 Gateway 斷線或關機
- **WHEN** 有 `FIND_SEC_DEF_OPT_PARAMS` 請求正在等待 IB 回覆，此時 Gateway 與 IB 斷線或執行正常關機
- **THEN** 系統 MUST 將所有在途請求立即補寫 `"[]"` 至對應的 `IBGateway:ReqIdSecDefOptParams:{id}`

### Requirement: FIND_SEC_DEF_OPT_PARAMS 查詢結果快取與同條件併發去重
系統 SHALL 對 `FIND_SEC_DEF_OPT_PARAMS` 依正規化查詢條件（`underlyingSymbol`、`underlyingSecType`、`underlyingConId`、`futFopExchange`）維護記憶體快取（TTL 10 分鐘）與同條件在途去重。系統 MUST 僅快取正常完成的非空結果，MUST NOT 快取因查無資料、TWS 錯誤、未連線或斷線產生的 `"[]"`。

#### Scenario: 十分鐘內重複查詢相同底層條件命中快取
- **WHEN** 相同 `(underlyingSymbol, underlyingSecType, underlyingConId, futFopExchange)` 在 10 分鐘內已正常取得非空結果，且下游再次以新 `id` 發出 `FIND_SEC_DEF_OPT_PARAMS`
- **THEN** 系統 MUST NOT 向 IB 重送請求，MUST 立即將快取結果寫入新的 `IBGateway:ReqIdSecDefOptParams:{id}`（TTL 300 秒），並回覆 ACK `ibApiId: 0`

#### Scenario: 相同條件併發查詢合併為單次 IB 請求
- **WHEN** 第一筆 `FIND_SEC_DEF_OPT_PARAMS` 仍在等待 IB 回覆時，下游以不同 `id` 送出相同查詢條件的第二筆請求
- **THEN** 系統 MUST NOT 向 IB 送出第二次請求；待 IB 回覆或失敗收尾時，MUST 將結果同步寫入兩筆請求各自的 `IBGateway:ReqIdSecDefOptParams:{id}`

#### Scenario: 失敗或空結果不寫入快取
- **WHEN** 某次 `FIND_SEC_DEF_OPT_PARAMS` 因 TWS 錯誤、查無資料或斷線而寫入 `"[]"`
- **THEN** 系統 MUST NOT 將該 `"[]"` 存入查詢快取，後續相同查詢 MUST 重新向 IB 請求
