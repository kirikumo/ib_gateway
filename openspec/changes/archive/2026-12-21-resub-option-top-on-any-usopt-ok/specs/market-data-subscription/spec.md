# Spec Delta

## ADDED Requirements

### Requirement: usopt 收到 2104 時重訂先前送出的選擇權 top
每次收到 `usopt` 場站的 2104 時，不論本行程先前是否曾收到 `usopt` 的 2103 或 2108，只要當時有送出時間早於或等於這次 2104 的選擇權 top 仍在訂閱中，系統 SHALL 取消並重新訂閱這些選擇權 top，並將重訂後對應的 SubTop 欄寫回 `"1"`。若當時沒有任何符合條件的選擇權 top，系統 SHALL 不執行重訂。這次 2104 之後才送出的選擇權 top MUST NOT 被這次重訂。

#### Scenario: 行程啟動後首次由訂閱喚醒 usopt
- **WHEN** 這個行程尚未收過 `usopt` 的 2103 或 2108，期間已送出並仍訂著選擇權 top，接著收到 `usopt` 的 2104
- **THEN** 系統 MUST 取消這些選擇權 top 並再送一次訂閱，且其 SubTop 欄 MUST 為 `"1"`

#### Scenario: 閒置期間的選擇權 top 在 2104 被重訂
- **WHEN** `usopt` 先出現 2108（或經 1100／1102 斷線恢復後處於閒置），期間已送出並仍訂著選擇權 top，接著收到 `usopt` 的 2104
- **THEN** 系統 MUST 取消該選擇權 top 並再送一次訂閱，且其 SubTop 欄 MUST 為 `"1"`

#### Scenario: 斷線當下重訂過的選擇權仍早於隨後的 2104
- **WHEN** `usopt` 的 2103 已經把當時的選擇權 top 重訂過，這些新請求仍早於隨後的 `usopt` 2104
- **THEN** 這次 2104 MUST 再取消並重訂這些選擇權 top

#### Scenario: 無符合條件的選擇權 top 時不重訂
- **WHEN** 收到 `usopt` 的 2104，且當時沒有任何送出時間早於或等於該次 2104 的選擇權 top 在訂
- **THEN** 系統 MUST NOT 送出取消或訂閱請求

#### Scenario: 恢復之後才訂的不重訂
- **WHEN** `usopt` 收到 2104 之後才送出另一筆選擇權 top
- **THEN** 這筆 MUST NOT 因為剛才那次 2104 被再訂一次

### Requirement: 非 usopt 場站的 2104 不觸發重訂
系統 MUST NOT 因 `usopt.nj` 或其他非 `usopt` 場站的 2104 而重訂 top 或 depth。

#### Scenario: usopt.nj 恢復
- **WHEN** 收到 `usopt.nj` 的 2104
- **THEN** 系統 MUST NOT 因此取消並重訂 top 或 depth

#### Scenario: 其他場站 2104 不重訂
- **WHEN** 收到非 `usopt` 場站（如 `usfarm`、`hfarm`）的 2104
- **THEN** 系統 MUST NOT 因此取消並重訂 top 或 depth

## MODIFIED Requirements

### Requirement: usopt 的 2104 不重訂外匯、股票與 depth
`usopt` 的 2104 重訂 MUST NOT 取消或重送外匯 top、股票 top 與 depth，也 MUST NOT 改寫該 depth 的 SubDepth 欄。

#### Scenario: 仍在訂的外匯 top 留著
- **WHEN** `usopt` 的 2104 重訂恢復前的選擇權 top，且同時有外匯 top 在訂
- **THEN** 該外匯 top MUST NOT 被這次 2104 取消或重送

#### Scenario: 仍在訂的 depth 留著
- **WHEN** `usopt` 的 2104 重訂恢復前的選擇權 top，且同時有 depth 在訂
- **THEN** 該 depth MUST NOT 被這次 2104 取消或重送，其 SubDepth 欄 MUST 維持原值

## REMOVED Requirements

### Requirement: usopt 恢復時重訂恢復前的選擇權 top
**Reason**: 舊需求要求本行程先收到 `usopt` 的 2103 或 2108，並將連續第二次 2104 排除在外。實務上程式在 `usopt` 已閒置時重啟、或經 `1100`／`1102` 重連且未再發 `2108` 時，本地狀態不會標為中斷，導致 22:45 喚醒 `usopt` 的那批選擇權無法在 `2104` 重訂。
**Migration**: 由新增需求「usopt 收到 2104 時重訂先前送出的選擇權 top」取代。

### Requirement: 其他 2104 不觸發這段重訂
**Reason**: 舊需求包含「啟動後第一個 `usopt` 2104 不重訂」的場景；移除 `usoptDown` 前置門檻後，啟動後若已有選擇權 top 在訂仍須於 `usopt` 2104 重訂，僅在無選擇權訂閱時略過。
**Migration**: 由新增需求「非 usopt 場站的 2104 不觸發重訂」與「usopt 收到 2104 時重訂先前送出的選擇權 top」的無訂閱場景取代。
