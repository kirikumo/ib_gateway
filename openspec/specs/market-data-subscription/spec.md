# market-data-subscription Specification

## Purpose

top 與 depth 的訂閱旗標表示訂閱請求的結果。usopt 從斷線或閒置恢復時，重訂恢復前已經送出的選擇權 top，避免叫醒場站的那次請求停在空快照。這次恢復不重訂外匯、股票與 depth。

## Requirements

### Requirement: SubTop 只表示訂閱請求的結果
系統 SHALL 在 `SUB_TOP_MARK` 的 top 請求送出後，把 `IBGateway:SubTop:{gw}` 的 `{exchange}:{pair}` 寫成 `"1"`。354 與 10089 SHALL 把該欄寫成 `"2"`。最後一個訂閱者解訂時 SHALL 刪除該欄。10090、10167，以及之後沒有新的買賣量，都 MUST NOT 改這個欄。

#### Scenario: 送出訂閱即寫 1
- **WHEN** 下游送出 `SUB_TOP_MARK`，且閘道接受並向 IB 送出 top 請求
- **THEN** 該合約的 SubTop 欄 MUST 為 `"1"`，且這發生在第一筆買賣量之前

#### Scenario: 沒有後續 tick 時旗標仍是 1
- **WHEN** 該欄已是 `"1"`，且之後沒有新的買賣價或買賣量
- **THEN** 該欄 MUST 維持 `"1"`

#### Scenario: 權限錯誤寫 2
- **WHEN** 該訂閱收到 354 或 10089
- **THEN** 該欄 MUST 為 `"2"`

#### Scenario: 延遲行情警告不改旗標
- **WHEN** 該訂閱收到 10090 或 10167，且該欄原為 `"1"`
- **THEN** 該欄 MUST 仍為 `"1"`

#### Scenario: 還有其他訂閱者時不解訂刪除
- **WHEN** 該合約還有其他訂閱者，其中一個解訂
- **THEN** 該欄 MUST 仍在

#### Scenario: 最後一個訂閱者離開才刪除
- **WHEN** 該合約的最後一個訂閱者解訂
- **THEN** 該欄 MUST 被刪除

### Requirement: SubDepth 只表示訂閱請求的結果
系統 SHALL 在 `SUB_ODBK_MARK` 的 depth 請求送出後，把 `IBGateway:SubDepth:{gw}` 的 `{exchange}:{pair}` 寫成 `"1"`。354 與 10089 SHALL 把該欄寫成 `"2"`。最後一個訂閱者解訂時 SHALL 刪除該欄。10090、10167，以及之後沒有新的深度更新，都 MUST NOT 改這個欄。

#### Scenario: 送出深度訂閱即寫 1
- **WHEN** 下游送出 `SUB_ODBK_MARK`，且閘道接受並向 IB 送出 depth 請求
- **THEN** 該合約的 SubDepth 欄 MUST 為 `"1"`

#### Scenario: 沒有後續深度更新時旗標仍是 1
- **WHEN** 該欄已是 `"1"`，且之後沒有新的深度更新
- **THEN** 該欄 MUST 維持 `"1"`

#### Scenario: 深度權限錯誤寫 2
- **WHEN** 該 depth 訂閱收到 354 或 10089
- **THEN** 該欄 MUST 為 `"2"`

#### Scenario: 深度最後一個訂閱者離開才刪除
- **WHEN** 該合約的最後一個 depth 訂閱者解訂
- **THEN** 該欄 MUST 被刪除

### Requirement: usopt 恢復時重訂恢復前的選擇權 top
`usopt` 先處於 2103 或 2108，之後第一次收到該場站的 2104 時，系統 SHALL 取消並重新訂閱所有在這次 2104 之前已經送出、且仍在訂閱中的選擇權 top。重訂後對應的 SubTop 欄 MUST 再寫成 `"1"`。這次處理 MUST 清掉 `usopt` 的中斷狀態。這次 2104 之後才送出的選擇權 top MUST NOT 被這次恢復重訂。

#### Scenario: 閒置期間的選擇權 top 在 2104 被重訂
- **WHEN** `usopt` 為 2108，期間已送出並仍訂著選擇權 top，接著收到 `usopt` 的 2104
- **THEN** 系統 MUST 取消該選擇權 top 並再送一次訂閱，且其 SubTop 欄 MUST 為 `"1"`

#### Scenario: 斷線當下重訂過的選擇權仍早於隨後的 2104
- **WHEN** `usopt` 的 2103 已經把當時的選擇權 top 重訂過，這些新請求仍早於隨後的 `usopt` 2104
- **THEN** 這次 2104 MUST 再取消並重訂這些選擇權 top

#### Scenario: 恢復之後才訂的不重訂
- **WHEN** `usopt` 已以 2104 恢復，之後才送出另一筆選擇權 top，且中間沒有新的 `usopt` 2103 或 2108
- **THEN** 這筆 MUST NOT 因為剛才那次 2104 被再訂一次

#### Scenario: 連續第二次 2104 不重訂
- **WHEN** `usopt` 已從 2103 或 2108 恢復過，且沒有新的 2103 或 2108，又收到 `usopt` 的 2104
- **THEN** 系統 MUST NOT 再重訂選擇權 top

### Requirement: usopt 的 2104 不重訂外匯、股票與 depth
`usopt` 從 2103 或 2108 進入 2104 的那次重訂 MUST NOT 取消或重送外匯 top、股票 top 與 depth，也 MUST NOT 改寫該 depth 的 SubDepth 欄。

#### Scenario: 仍在訂的外匯 top 留著
- **WHEN** `usopt` 的 2104 重訂恢復前的選擇權 top，且同時有外匯 top 在訂
- **THEN** 該外匯 top MUST NOT 被這次 2104 取消或重送

#### Scenario: 仍在訂的 depth 留著
- **WHEN** `usopt` 的 2104 重訂恢復前的選擇權 top，且同時有 depth 在訂
- **THEN** 該 depth MUST NOT 被這次 2104 取消或重送，其 SubDepth 欄 MUST 維持原值

### Requirement: 其他 2104 不觸發這段重訂
系統 MUST NOT 因 `usopt.nj` 或其他非 `usopt` 場站的 2104 而重訂 top。這個行程裡 `usopt` 尚未出現 2103 或 2108 就收到的 `usopt` 2104，MUST NOT 重訂 top。

#### Scenario: usopt.nj 恢復
- **WHEN** 收到 `usopt.nj` 的 2104
- **THEN** 系統 MUST NOT 因此取消並重訂 top 或 depth

#### Scenario: 啟動後第一個 usopt 2104
- **WHEN** 這個行程還沒有收過 `usopt` 的 2103 或 2108，就收到 `usopt` 的 2104
- **THEN** 系統 MUST NOT 重訂既有的 top 或 depth

### Requirement: 既有的全部重訂維持
317、2103、2105、2108 MUST 繼續重訂當時所有的 depth、top 與選擇權 top。任一場站的 2104 MUST NOT 把 SubTop 或 SubDepth 欄改成 `"2"`。

#### Scenario: 其他場站 2103 仍重訂全部
- **WHEN** 收到 `hfarm` 的 2103
- **THEN** 系統 MUST 重訂當時所有 depth、外匯 top 與選擇權 top

#### Scenario: usopt 2108 仍先全部重訂
- **WHEN** 收到 `usopt` 的 2108
- **THEN** 系統 MUST 先重訂當時所有 depth、top 與選擇權 top

#### Scenario: 2104 不寫成訂閱錯誤
- **WHEN** 收到 `usopt` 的 2104
- **THEN** 系統 MUST NOT 因這則訊息把任何 SubTop 或 SubDepth 欄改成 `"2"`
