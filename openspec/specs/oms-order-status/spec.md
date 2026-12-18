# oms-order-status Specification

## Purpose

定義 OMS 訂單 JSON 何時沿用 gateway 自行標上的拒絕或取消，以及何時改跟 IB 後來的 order status。

## Requirements

### Requirement: 仍在掛的狀態清掉自行標籤
IB order status 是 `PreSubmitted`、`PendingSubmit`、`Submitted` 或 `PendingCancel` 時，系統 SHALL 先清掉先前自行標上的拒絕或取消標籤與原因，再寫這次的 IB 狀態。同一筆 order status 觸發的每一筆 OMS 寫入，`status` MUST 是這次的 IB 狀態，且 MUST NOT 含先前的拒絕或取消原因。

#### Scenario: 改單拒絕後下一筆仍是 Submitted
- **WHEN** gateway 已因 error 201 把單標成 `Rejected` 並寫過 OMS，其後 IB order status 為 `Submitted`，且這次沒有新的 error code
- **THEN** 這次 OMS 的 `status` MUST 是 `Submitted`，且 JSON MUST NOT 含該 201 的原因文字

#### Scenario: 舊物件與新物件寫出同一狀態
- **WHEN** 同一筆仍在掛的 order status 先更新已標成 `Rejected` 的舊訂單物件，再更新沒有該標籤的新訂單物件，兩者都寫 OMS
- **THEN** 兩筆 OMS 的 `status` MUST 都是這次的 IB 狀態，且都 MUST NOT 含先前的拒絕原因

#### Scenario: 人工改價後的價量
- **WHEN** 標籤被這次仍在掛的 order status 清掉，且該次回報的限價與剩餘數量已更新
- **THEN** OMS MUST 寫出這次的限價與剩餘數量

### Requirement: 沒有後續仍在掛狀態時保留拒絕
error 201 仍 SHALL 把尚未被後續仍在掛狀態蓋過的單標成 `Rejected`，並把原因寫進 OMS。`Filled`、`Cancelled`、`Inactive`、`Unknown` MUST NOT 清掉已有的拒絕或取消標籤與原因。

#### Scenario: 新單只有 201
- **WHEN** 新單收到 error 201，其後沒有 `PreSubmitted`、`PendingSubmit`、`Submitted` 或 `PendingCancel`
- **THEN** OMS 的 `status` MUST 仍是 `Rejected`，且 MUST 含該 201 的原因

#### Scenario: 取消原因留在 Cancelled
- **WHEN** gateway 已標成 `Cancelled` 並帶原因，其後 IB order status 為 `Cancelled`
- **THEN** OMS 的 `status` MUST 仍是 `Cancelled`，且原因 MUST 仍在

#### Scenario: Inactive 不清標籤
- **WHEN** gateway 已標成 `Rejected`，其後 IB order status 為 `Inactive`
- **THEN** OMS 的 `status` MUST 仍是 `Rejected`，且原因 MUST 仍在
