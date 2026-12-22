# Spec Delta

## ADDED Requirements

### Requirement: 多訂閱者或重複訂閱複用既有活躍行情串流
收到 `SUB_TOP_MARK` 或 `SUB_ODBK_MARK` 時，若該合約已有活躍訂閱任務且非權限失敗狀態，系統 SHALL 僅將該 `botId` 加入訂閱者集合、維持 `SubTop`／`SubDepth` 為 `"1"` 並回傳既有請求 ID，MUST NOT 取消或重開向 IB 的行情訂閱。僅於尚無活躍任務或先前訂閱已因 `354`／`10089` 失敗時，系統 SHALL 向 IB 送出新的訂閱請求；權限錯誤處理 MUST 依請求 ID 區分 top 與 depth，不得互相誤標。

#### Scenario: 第二支策略訂閱同合約直接複用不重開 IB 串流
- **WHEN** 策略 A 已透過 `SUB_TOP_MARK` 或 `SUB_ODBK_MARK` 建立某合約的活躍訂閱，策略 B 在任何時間點（含數十毫秒內）對同一合約送出相同訂閱指令
- **THEN** 系統 MUST 將策略 B 加入該合約的訂閱者集合、維持對應旗標為 `"1"` 並回傳既有請求 ID，MUST NOT 向 IB 送出取消或新的行情訂閱請求

#### Scenario: 同一策略重複送出訂閱不中斷既有串流
- **WHEN** 某策略對已處於活躍且無權限錯誤狀態的合約再次送出 `SUB_TOP_MARK` 或 `SUB_ODBK_MARK`
- **THEN** 系統 MUST 複用既有訂閱並回傳既有請求 ID，MUST NOT 取消或重開 IB 行情串流

#### Scenario: 先前因 354 或 10089 失敗後再次訂閱可重新送出請求
- **WHEN** 某合約先前的 top 或 depth 訂閱收到 IB `354` 或 `10089` 而將對應旗標寫成 `"2"`，之後有策略再次對該合約送出 `SUB_TOP_MARK` 或 `SUB_ODBK_MARK`
- **THEN** 系統 MUST 不複用失敗狀態的舊任務，而向 IB 送出新的訂閱請求並將對應旗標寫回 `"1"`

#### Scenario: depth 與 top 權限錯誤依請求 ID 分離互不誤標
- **WHEN** 同一合約同時訂有 depth 與 top，其中僅 depth（或僅 top）的請求 ID 收到 `354` 或 `10089`
- **THEN** 系統 MUST 僅將對應請求 ID 所屬的 `SubDepth`（或 `SubTop`）標記為 `"2"` 與失敗狀態，MUST NOT 影響另一通道的狀態與訂閱者集合
