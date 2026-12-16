# Spec Delta

## ADDED Requirements

### Requirement: 仍在掛的回報蓋過 rejected
上一筆推出的 `status` 是 `rejected` 時，隨後的 `PreSubmitted`、`PendingSubmit`、`Submitted` 或 `PendingCancel`，且這次剩餘大於 0，系統 SHALL 把該 `orderRef` 寫回 `RM:IBKR:{account}:open` 再推送。前三個的 `status` MUST 是 `new`，`PendingCancel` MUST 是 `cancelling`。`remainedQty` MUST 是這次的剩餘。`updateTimeMs` MUST 嚴格大於上一筆。這次的限價 MUST 是這次回報上的限價。

#### Scenario: 改單拒絕後仍在掛
- **WHEN** 連線期間已因 IB 狀態 `Rejected` 刪除該 field 並推送 `rejected`，其後 IB 狀態為 `Submitted`，且這次剩餘大於 0
- **THEN** 系統 MUST 把該 `orderRef` 寫回 `open`，`status` 為 `new`，`remainedQty` 為這次的剩餘，`updateTimeMs` 大於該筆 `rejected`

#### Scenario: 改單拒絕後轉為撤銷中
- **WHEN** 上一筆推出的 `status` 是 `rejected`，其後 IB 狀態為 `PendingCancel`，且這次剩餘大於 0
- **THEN** 該單 MUST 回到 `open`，`status` 為 `cancelling`，`remainedQty` 為這次的剩餘

### Requirement: 其他回報不解開 rejected
`Inactive`、`Unknown`、`ApiPending`、`PreCancelled` MUST NOT 把已推出 `rejected` 的單寫回 `open`。上一筆是 `filled` 或 `cancelled` 時，後續回報 MUST NOT 寫回 `open`。這次回報是終態，或剩餘為 0，MUST NOT 寫回 `open`。

#### Scenario: Inactive 不解開 rejected
- **WHEN** 上一筆推出的 `status` 是 `rejected`，其後 IB 狀態為 `Inactive` 或 `Unknown`，且剩餘大於 0
- **THEN** 系統 MUST NOT 把該單寫回 `open`

#### Scenario: 已成交不再進 open
- **WHEN** 上一筆推出的 `status` 是 `filled` 或 `cancelled`，其後 IB 狀態為 `Submitted` 且剩餘大於 0
- **THEN** 系統 MUST NOT 把該單寫回 `open`

#### Scenario: 剩餘為 0 不寫回
- **WHEN** 上一筆推出的 `status` 是 `rejected`，其後 IB 狀態為 `Submitted` 且這次剩餘為 0
- **THEN** 系統 MUST NOT 把該單寫回 `open`
