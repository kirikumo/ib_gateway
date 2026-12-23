# contract-details-query Specification

## Purpose

帳戶快照與下單會反覆帶出同一批合約。這份規格規定已取得的合約何時不再向 IB 重查，以及何時才刷新 Redis 上的合約快取。

## Requirements

### Requirement: 二十四小時內的合約不再向 IB 重查
系統 SHALL 以 `IBGateway:Contract:` 後面那一段合約名稱記住成功取得的合約細節。同一名稱再次出現，且距離上次成功取得短於 24 小時時，系統 MUST NOT 向 IB 送出該名稱的 `reqContractDetails`，也 MUST NOT 重寫 `IBGateway:Contract:{名稱}` 的內容或 TTL。呼叫端 MUST 仍讀得到這份已記住的細節。這個名稱若還會連帶再查一次（例如 SMART 再查沒有交易所的合約），那些連帶查詢也 MUST NOT 送出。

#### Scenario: 三十秒後同一持倉再出現
- **WHEN** `SEHK:STK:HKD-1` 的細節已在 24 小時內成功取得，且帳戶快照再次帶出這個名稱
- **THEN** 系統 MUST NOT 對 `SEHK:STK:HKD-1` 送出 `reqContractDetails`，且 MUST NOT 重寫 `IBGateway:Contract:SEHK:STK:HKD-1`

#### Scenario: 下單或依快取查詢命中同一份細節
- **WHEN** 下單或依快取查詢合約時，該合約名稱已在 24 小時內成功取得
- **THEN** 呼叫端 MUST 拿到已記住的細節，且系統 MUST NOT 再向 IB 重查

#### Scenario: 快取命中時不印逐筆查詢日誌
- **WHEN** 同一合約名稱在 24 小時內再次出現
- **THEN** 系統 MUST NOT 為這次出現印出合約查詢或合約 Redis 寫入日誌

### Requirement: 沒有成功細節的合約立刻查
系統 SHALL 在記憶體沒有該合約名稱的成功細節時向 IB 查詢。沒有成功時間的快取 MUST 視同沒有成功細節。同一名稱在同一次爆發裡再次出現時，系統 MUST NOT 在前一次查詢還在冷卻時再送一次。

#### Scenario: 第一次見到的持倉
- **WHEN** 帳戶快照帶出一個記憶體裡沒有成功細節的合約名稱
- **THEN** 系統 MUST 向 IB 查詢該合約

#### Scenario: 同一秒內同一名稱出現兩次
- **WHEN** 同一個尚未成功取得的合約名稱在同一秒內出現第二次
- **THEN** 系統 MUST NOT 送出第二次 `reqContractDetails`

### Requirement: 滿二十四小時才刷新
距離上次成功取得已達 24 小時的合約，系統 SHALL 在該名稱再次出現時再向 IB 查一次。成功回覆後 MUST 重寫對應的 `IBGateway:Contract:{名稱}`，TTL 與現況相同。回覆尚未到達時，讀取端 MUST 仍使用上一份成功細節。

#### Scenario: 過期後的下一次出現
- **WHEN** 已記住的合約距離上次成功取得已達 24 小時，且該名稱再次出現
- **THEN** 系統 MUST 再向 IB 查詢，成功後 MUST 重寫 `IBGateway:Contract:{名稱}`

#### Scenario: 刷新查詢尚未回來
- **WHEN** 已送出刷新查詢，但 IB 尚未回覆
- **THEN** 讀取端 MUST 仍拿到上一份成功細節

### Requirement: FIND_CONTRACTS_TO_REDIS 查詢結果快取與同條件併發去重
系統 SHALL 對 `FIND_CONTRACTS_TO_REDIS` 依正規化後的查詢合約條件維護記憶體快取（TTL 10 分鐘）與同條件在途去重。系統 MUST 僅快取正常由 IB 完成且結果非空的合約列表，MUST NOT 快取查無合約、TWS 錯誤、未連線或斷線產生的 `"[]"`。快取命中時，系統 MUST 直接將快取的 JSON 陣列寫入本次請求的 `IBGateway:ReqIdContract:{id}`（TTL 300 秒）並回覆 ACK `ibApiId: 0`，且 MUST NOT 向 IB 重送 `reqContractDetails`。

#### Scenario: 十分鐘內重複查詢相同條件命中快取
- **WHEN** 相同查詢條件的 `FIND_CONTRACTS_TO_REDIS` 在 10 分鐘內已正常取得非空合約列表，且下游以新 `id` 再次查詢相同條件
- **THEN** 系統 MUST NOT 向 IB 送出 `reqContractDetails`，MUST 立即將快取內容寫入新的 `IBGateway:ReqIdContract:{id}`（TTL 300 秒），並於 ACK 頻道回覆 `ibApiId: 0`

#### Scenario: 相同條件併發查詢合併為單次 IB 請求
- **WHEN** 第一筆 `FIND_CONTRACTS_TO_REDIS` 仍在等待 IB 回覆時，下游以不同 `id` 送出相同查詢條件的第二筆請求
- **THEN** 系統 MUST NOT 向 IB 送出第二次 `reqContractDetails`；待 IB 回覆或失敗收尾時，MUST 將同一份結果分別寫入兩筆請求各自的 `IBGateway:ReqIdContract:{id}`

#### Scenario: 查詢結果為空或失敗時不快取
- **WHEN** 某次 `FIND_CONTRACTS_TO_REDIS` 因查無合約、TWS 錯誤或斷線而寫入 `"[]"`
- **THEN** 系統 MUST NOT 將 `"[]"` 存入查詢快取，後續相同查詢 MUST 重新向 IB 請求

#### Scenario: 快取超過十分鐘後重新向 IB 查詢
- **WHEN** 某組查詢條件的快取距離寫入已達 10 分鐘，且下游再次發出 `FIND_CONTRACTS_TO_REDIS`
- **THEN** 系統 MUST 重新向 IB 送出 `reqContractDetails`，並以新結果更新快取與寫入 `IBGateway:ReqIdContract:{id}`

### Requirement: FIND_CONTRACTS_TO_REDIS 在未連線、參數無效或斷線關機時立即收尾
系統 SHALL 在 `FIND_CONTRACTS_TO_REDIS` 缺少有效 `contract` 物件、送出當下 Gateway 未連線，或查詢在途時 Gateway 斷線／正常關機的情況下，立即寫入 `"[]"` 至 `IBGateway:ReqIdContract:{id}`（TTL 300 秒），使輪詢呼叫端得以立即結束而不必等到逾時。參數無效或未連線時，系統 MUST 同時於 ACK 頻道回覆 `ibApiId: 0` 與非空 `err`。

#### Scenario: 送出指令時 Gateway 未連線
- **WHEN** Gateway 尚未與 IB 建立連線時收到 `FIND_CONTRACTS_TO_REDIS`
- **THEN** 系統 MUST NOT 回傳前一次請求的 `ibApiId`，MUST 立即寫入 `"[]"` 至 `IBGateway:ReqIdContract:{id}`，並於 ACK 頻道回覆 `ibApiId: 0` 與未連線錯誤訊息 `err`

#### Scenario: 缺少 contract 參數
- **WHEN** `FIND_CONTRACTS_TO_REDIS` 的 payload 缺少 `contract` 物件
- **THEN** 系統 MUST 立即寫入 `"[]"` 至 `IBGateway:ReqIdContract:{id}`，並於 ACK 頻道回覆 `ibApiId: 0` 與錯誤訊息 `err`

#### Scenario: 查詢在途時 Gateway 斷線或關機
- **WHEN** 有 `FIND_CONTRACTS_TO_REDIS` 請求正在等待 IB 回覆，此時 Gateway 與 IB 斷線或執行正常關機
- **THEN** 系統 MUST 將所有在途請求立即補寫 `"[]"` 至對應的 `IBGateway:ReqIdContract:{id}`
