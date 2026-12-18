# Spec Delta

## MODIFIED Requirements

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
