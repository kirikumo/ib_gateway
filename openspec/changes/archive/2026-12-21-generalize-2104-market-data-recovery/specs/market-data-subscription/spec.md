# Spec Delta

## REMOVED Requirements

### Requirement: usopt 收到 2104 時重訂先前送出的選擇權 top
**Reason**: 不應假設非選擇權市場一定存在常駐訂閱；所有行情場站都可能因閒置或重啟處於休眠並在首筆訂閱喚醒時停在無報價狀態，因此由通用的全場站 `2104` 資產分區與合併重訂需求取代。
**Migration**: 見本變更中新增的 `任一行情場站收到 2104 時依資產分區與安全退路重訂先前送出的 top 訂閱`。

### Requirement: usopt 的 2104 不重訂外匯、股票與 depth
**Reason**: 資產分區隔離與 depth 排除規則已推廣至所有行情場站的 `2104` 事件。
**Migration**: 見本變更中新增的 `任一行情場站收到 2104 時依資產分區與安全退路重訂先前送出的 top 訂閱` 與 `任一場站的 2104 不重訂 depth`。

### Requirement: 非 usopt 場站的 2104 不觸發重訂
**Reason**: 非 `usopt` 場站（包含 `usopt.nj`、`usfarm`、`hfarm`、`cashfarm`、`usfuture` 等）同樣可能因閒置喚醒而卡住，需納入 `2104` 自動恢復。
**Migration**: 見本變更中新增的 `任一行情場站收到 2104 時依資產分區與安全退路重訂先前送出的 top 訂閱`。

## ADDED Requirements

### Requirement: 任一行情場站收到 2104 時依資產分區與安全退路重訂先前送出的 top 訂閱
收到任一行情場站（訊息含 `OK:<farm>`）的 `2104` 時，不論先前是否曾收過該場站的 `2103` 或 `2108`，系統 SHALL 依資產分區取消並重訂先前已送出的活躍 top 或選擇權 top，並將對應 `SubTop` 欄寫回 `"1"`：`usopt` 與 `usopt.nj` 僅重訂選擇權 top；`cashfarm` 僅重訂 `CASH` top；`usfuture` 僅重訂 `FUT` top 與 `FOP` 選擇權 top；其他所有場站（含未列舉場站）安全重訂全部 top 與選擇權 top。無符合訂閱或已斷線時 SHALL 不送出請求。

#### Scenario: usopt 或 usopt.nj 2104 僅重訂選擇權 top
- **WHEN** 同時訂有選擇權 top、股票 top 與外匯 top，接著收到 `usopt` 或 `usopt.nj` 的 `2104`
- **THEN** 系統 MUST 在合併視窗後僅取消並重訂送出時間早於或等於該次 `2104` 的選擇權 top，且其 `SubTop` 欄 MUST 為 `"1"`；股票 top 與外匯 top MUST NOT 被重訂

#### Scenario: cashfarm 2104 僅重訂外匯 top
- **WHEN** 同時訂有外匯（`CASH`）top、股票 top 與選擇權 top，接著收到 `cashfarm` 的 `2104`
- **THEN** 系統 MUST 在合併視窗後僅取消並重訂送出時間早於或等於該次 `2104` 的外匯 top，且其 `SubTop` 欄 MUST 為 `"1"`；股票 top 與選擇權 top MUST NOT 被重訂

#### Scenario: usfuture 2104 僅重訂期貨與期貨選擇權 top
- **WHEN** 同時訂有期貨（`FUT`）top、期貨選擇權（`FOP`）選擇權 top、股票（`STK`）top 與股票選擇權（`OPT`）選擇權 top，接著收到 `usfuture` 的 `2104`
- **THEN** 系統 MUST 在合併視窗後僅取消並重訂送出時間早於或等於該次 `2104` 的 `FUT` 與 `FOP` 訂閱；`STK` 與 `OPT` MUST NOT 被重訂

#### Scenario: 股指或未知場站 2104 安全重訂全部 top 與選擇權 top
- **WHEN** 本行程先前未收過 `usfarm`（或未列舉的新場站名稱）的 `2103`／`2108`，期間已送出並仍訂著股票 top 與選擇權 top，接著收到該場站的 `2104`
- **THEN** 系統 MUST 在合併視窗後取消並重訂所有送出時間早於或等於該次 `2104` 的 top 與選擇權 top，且其 `SubTop` 欄 MUST 為 `"1"`

#### Scenario: 無符合條件的訂閱或已斷線時不重訂
- **WHEN** 收到任一場站的 `2104`，但視窗結束時沒有任何符合資產分區與時間門檻的活躍訂閱，或與 TWS 連線已中斷
- **THEN** 系統 MUST NOT 送出任何取消或訂閱請求

### Requirement: 短視窗內連續的 2104 合併為單輪重訂
短合併視窗內連續收到的多個 `2104` SHALL 合併其目標資產分區並以最新一筆 `2104` 的時間為門檻，在視窗結束後僅執行單輪重訂。送出時間晚於該批次最新 `2104` 的訂閱 MUST NOT 被該批次重訂。

#### Scenario: 短視窗內連續多個 2104 合併為單輪重訂
- **WHEN** 在合併視窗時間內依序收到多個場站（如 `hfarm`、`usfarm`、`cashfarm`、`usopt`）的 `2104`
- **THEN** 系統 MUST 將這些事件的目標資產分區合併，並在視窗結束後僅執行一輪重訂，門檻時間為最後一筆 `2104` 的時間

#### Scenario: 批次最新 2104 之後才送出的訂閱不被該批次重訂
- **WHEN** 某筆訂閱的送出時間晚於該合併批次最新一筆 `2104` 的時間
- **THEN** 該筆訂閱 MUST NOT 被該批次重訂

### Requirement: 任一場站的 2104 不重訂 depth
任一場站的 `2104` 合併重訂 MUST NOT 取消或重送 depth 訂閱，也 MUST NOT 改寫任何 depth 的 `SubDepth` 欄。

#### Scenario: 2104 重訂 top 時 depth 維持不變
- **WHEN** 同時訂有 depth 與 top，接著收到任一場站（如 `usfarm`、`hfarm`、`usopt`）的 `2104`
- **THEN** 該 depth 訂閱 MUST NOT 被取消或重送，其 `SubDepth` 欄 MUST 維持原值

### Requirement: 自動重訂維持訂閱與權限錯誤狀態一致性
自動重訂（包含 `2104` 合併重訂與 `317`、`2103`、`2105`、`2108` 的全部重訂）執行前 MUST 確認該合約仍有活躍訂閱者且當前登記的訂閱實例尚未被退訂或替換；已被最後一個訂閱者退訂的合約 MUST NOT 被背景重訂重新訂閱。每次自動重訂送出新請求後，系統 SHALL 同步更新該合約對應的請求識別與錯誤狀態映射，使後續若針對新請求收到 `354` 或 `10089` 時，仍能將對應的 `SubTop` 或 `SubDepth` 欄寫成 `"2"`。

#### Scenario: 退訂與背景重訂併發時不復活已退訂合約
- **WHEN** 某合約在合併視窗等待或背景重訂準備期間，其最後一個訂閱者完成退訂
- **THEN** 背景重訂 MUST 跳過該合約，不得再向 IB 送出該合約的訂閱請求，也不得將其 `SubTop` 欄寫回 `"1"`

#### Scenario: 重訂後收到 354 或 10089 仍將 SubTop 寫為 2
- **WHEN** 某 top 或選擇權 top 經由 `2104` 或全部重訂送出新請求，之後 IB 對該新請求回報 `354` 或 `10089`
- **THEN** 系統 MUST 將該合約對應的 `SubTop` 欄寫成 `"2"`

#### Scenario: 全部重訂後收到 354 或 10089 仍將 SubDepth 寫為 2
- **WHEN** 某 depth 經由全部重訂送出新請求，之後 IB 對該新請求回報 `354` 或 `10089`
- **THEN** 系統 MUST 將該合約對應的 `SubDepth` 欄寫成 `"2"`

### Requirement: 無價格的 snapshot 結束不廣播空盤口
top 與選擇權 top 的 snapshot 結束時，若該訂閱尚未收到任何買價（bid）或賣價（ask），系統 MUST NOT 向 `full_odbk_channel` 廣播空盤口。若已收到至少一邊的買價或賣價，系統 SHALL 照常廣播盤口。

#### Scenario: 無買賣價時 snapshot 結束不廣播
- **WHEN** 某低流動性或休市合約的 top 或選擇權 top 尚未收到任何買價與賣價，接著收到 snapshot 結束回調
- **THEN** 系統 MUST NOT 向 `full_odbk_channel` 發布盤口訊息

#### Scenario: 已有買價或賣價時 snapshot 結束正常廣播
- **WHEN** 某 top 或選擇權 top 已收到買價或賣價，接著收到 snapshot 結束回調
- **THEN** 系統 SHALL 向 `full_odbk_channel` 發布盤口訊息
