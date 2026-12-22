# market-data-subscription Specification

## Purpose

top 與 depth 的訂閱旗標表示訂閱請求的結果。任一行情場站收到 2104 恢復時，依資產分區與安全退路於短視窗合併後重訂恢復前已送出的活躍 top 或選擇權 top（不重訂 depth），並維持重訂併發與錯誤映射一致性，且不在無買賣價時於 snapshot 結束廣播空盤口。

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

### Requirement: 任一行情場站收到 2104 時依市場區域與資產分區重訂先前送出的 top 訂閱
收到任一行情場站（含 `OK:<farm>`）的 `2104` 時，系統 SHALL 依市場區域與資產分區重訂送出時間早於或等於該批次最新 `2104` 的活躍訂閱並將 `SubTop` 寫回 `"1"`：`usfarm`／`usfarm.nj` 僅重訂美區（及未知區域）非 `CASH`／非 `FUT` top；`usopt`／`usopt.nj` 僅重訂美區（及未知區域）`OPT`；`usfuture`／`usfuture.nj` 僅重訂美區（及未知區域）`FUT` 與 `FOP`；`cashfarm` 僅重訂 `CASH`；`hfarm`、`jfarm`、`afarm`、`cafarm`、`eufarm`／`eufarmnj` 各自僅重訂所屬區域（及未知區域）的非 `CASH` top 與選擇權 top；未知場站重訂全部 top 與選擇權。無目標或斷線時不動作，且 MUST NOT 將 `SubTop`／`SubDepth` 改成 `"2"`。

#### Scenario: usfarm 或 usfarm.nj 2104 僅重訂美區股指 top 不重訂他區股票或選擇權
- **WHEN** 同時訂有美區股票／指數 top（如 `AAPL`、`CBOE:SPX`）、港／加／澳／歐／日股票 top、外匯 top、期貨 top 與選擇權 top，接著收到 `usfarm` 或 `usfarm.nj` 的 `2104`
- **THEN** 系統 MUST 僅重訂美區（及未知區域）的非 `CASH`／非 `FUT` top；其他區域股票 top、外匯 top、期貨 top 與任何選擇權 top MUST NOT 被重訂

#### Scenario: usopt 或 usopt.nj 2104 僅重訂美區與未知區域 OPT
- **WHEN** 同時訂有美區 `OPT`（包含無 `primaryExch` 的 `SMART` 美股選擇權如 SPXW）、非美區 `OPT`、期貨選擇權 `FOP` 與各區股票 top，接著收到 `usopt` 或 `usopt.nj` 的 `2104`
- **THEN** 系統 MUST 僅重訂美區（及未知區域）的 `OPT` 且 `SubTop` 為 `"1"`；非美區 `OPT`、美區 `FOP` 與各區股票 top MUST NOT 被重訂

#### Scenario: usfuture 或 usfuture.nj 2104 僅重訂美區與未知區域期貨及期貨選擇權
- **WHEN** 同時訂有美區 `FUT`／`FOP`（如 `CME`）、非美區 `FUT`／`FOP`（如 `HKFE` 或 `EUREX`）、股票 top 與 `OPT`，接著收到 `usfuture` 或 `usfuture.nj` 的 `2104`
- **THEN** 系統 MUST 僅重訂美區（及未知區域）的 `FUT` 與 `FOP`；非美區 `FUT`／`FOP`、股票 top 與 `OPT` MUST NOT 被重訂

#### Scenario: 非美區域場站 2104 僅重訂該區域股票、期貨與選擇權且不跨區干擾
- **WHEN** 同時訂有港亞太（`HK_APAC`）、日本（`JP`）、澳洲（`AU`）、加拿大（`CA`）、歐洲（`EU`）及美區（`US`）的股票、期貨與選擇權，接著收到其中單一場站（如 `jfarm`、`hfarm`、`afarm`、`cafarm` 或 `eufarm`）的 `2104`
- **THEN** 系統 MUST 僅重訂該場站對應區域（及未知區域）的非 `CASH` top（含當地股票、指數、期貨）與選擇權 top（含當地 `OPT`、`FOP`）；其他所有已判定區域的訂閱與 `CASH` top MUST NOT 被重訂

#### Scenario: cashfarm 2104 僅重訂外匯 top
- **WHEN** 同時訂有外匯（`CASH`）top 與各區股票、期貨、選擇權 top，接著收到 `cashfarm` 的 `2104`
- **THEN** 系統 MUST 僅重訂 `CASH` top；其他資產類型 MUST NOT 被重訂

#### Scenario: 未知區域合約與未知場站皆有零漏救退路
- **WHEN** 某合約詳情不足以判定區域（歸為未知區域）且收到對應該合約資產類型的任一區域場站 `2104`，或收到未列舉的新行情場站 `2104`
- **THEN** 系統 MUST 將該訂閱納入重訂，且無目標或已斷線時 MUST NOT 送出請求或將 `SubTop`／`SubDepth` 改為 `"2"`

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

### Requirement: 2105、2103、2108 不觸發即時行情重訂，317 僅重訂 depth
`2105`（HMDS 斷線）、`2103`（行情場站斷線）與 `2108`（行情場站閒置）MUST NOT 觸發即時 depth、top 或選擇權 top 重訂。`317`（depth 重置）SHALL 僅重訂活躍 depth 訂閱。TWS 連線重建 SHALL 重訂全部活躍 depth、top 與選擇權 top。

#### Scenario: 2105 歷史資料場站斷線不重訂即時行情
- **WHEN** 收到 `2105`（如 `apachmds` 或 `fundfarm`）
- **THEN** 系統 MUST NOT 取消或重訂任何 depth、top 或選擇權 top

#### Scenario: 2103 場站斷線與 2108 場站閒置不立即重訂
- **WHEN** 收到任一場站的 `2103` 或 `2108`
- **THEN** 系統 MUST NOT 立即重訂任何 depth、top 或選擇權 top，行情恢復交由隨後的 `2104` 處理

#### Scenario: 317 深度重置僅重訂 depth
- **WHEN** 收到 `317` 且同時訂有 depth、top 與選擇權 top
- **THEN** 系統 MUST 僅取消並重訂活躍 depth 訂閱，MUST NOT 取消或重訂 top 或選擇權 top

#### Scenario: TWS 連線重建時重訂全部活躍行情
- **WHEN** 與 TWS 的連線重建並進入連線後恢復流程
- **THEN** 系統 SHALL 重訂當時全部活躍的 depth、top 與選擇權 top

### Requirement: top 與選擇權 top 採單一 streaming 訂閱且批次重訂具備節流與單次行情模式設定
每次訂閱或重訂 top 與選擇權 top 時，系統 SHALL 僅送出單一 `snapshot=false` 的 streaming 請求，MUST NOT 同時送出額外的 `snapshot=true` 請求。延遲行情模式設定（`reqMktDataType`）SHALL 於新連線首次訂閱、`1102` 連線恢復與各批次重訂開始前統一送出一次，MUST NOT 於批次迴圈內逐檔重複送出。批次重訂多筆合約時 SHALL 以固定間隔 pacing 逐檔送出。

#### Scenario: 訂閱或重訂單一合約僅送出一筆 streaming 請求
- **WHEN** 系統訂閱或重訂一筆 top 或選擇權 top
- **THEN** 系統 MUST 僅向 IB 送出一筆 `snapshot=false` 請求，不再送出配對的 `snapshot=true` 請求

#### Scenario: 批次重訂前僅送出一次 reqMktDataType 並逐檔節流
- **WHEN** 系統透過 `2104`、`317` 或連線重建批次重訂多筆合約
- **THEN** 系統 SHALL 於批次開始前僅送出一次 `reqMktDataType`，並以固定 pacing 間隔逐檔取消與重訂

#### Scenario: 收到 1102 連線恢復後補送一次 reqMktDataType
- **WHEN** 系統收到 IB `code:1102`（連線恢復且資料維持）
- **THEN** 系統 SHALL 補送一次 `reqMktDataType` 確保延遲行情模式維持生效

### Requirement: 自動重訂與節流排隊維持訂閱與權限錯誤狀態一致性
自動重訂（包含 `2104` 合併重訂、`317` depth 重訂與連線重建全部重訂）於每檔實際送出前（含 pacing 等待出列後）MUST 再次確認仍連線、該合約仍有活躍訂閱者且當前登記實例未被退訂或替換；已退訂合約 MUST NOT 被復活。送出新請求後 SHALL 同步更新請求識別與錯誤狀態映射，使新請求收到 `354` 或 `10089` 時仍將 `SubTop`／`SubDepth` 寫成 `"2"`。

#### Scenario: pacing 排隊或合併視窗期間退訂時不復活已退訂合約
- **WHEN** 某合約在 `2104` 合併視窗或 30ms pacing 排隊等待期間，其最後一個訂閱者完成退訂
- **THEN** 背景重訂在該合約出列時 MUST 跳過它，不得向 IB 送出訂閱請求，也不得將 `SubTop` 寫回 `"1"`

#### Scenario: 重訂後收到 354 或 10089 仍將 SubTop 寫為 2
- **WHEN** 某 top 或選擇權 top 經由自動重訂送出新請求，之後 IB 對該新請求回報 `354` 或 `10089`
- **THEN** 系統 MUST 將該合約對應的 `SubTop` 欄寫成 `"2"`

#### Scenario: depth 重訂後收到 354 或 10089 仍將 SubDepth 寫為 2
- **WHEN** 某 depth 經由 `317` 或連線重建重訂送出新請求，之後 IB 對該新請求回報 `354` 或 `10089`
- **THEN** 系統 MUST 將該合約對應的 `SubDepth` 欄寫成 `"2"`

### Requirement: top 與選擇權 top 盤口採 leading-edge 微聚合推播並保留有效 delayMs
top 與選擇權 top 收到買賣量更新時，系統 SHALL 採用固定上限的 leading-edge 微聚合視窗（不因後續更新推遲計時）合併 `full_odbk_channel` 推播，並於同一視窗內買賣雙邊皆更新時提早發布；已取消或替換的舊訂閱 MUST NOT 再送出待發盤口。重複收到相同非即時行情模式時 MUST NOT 將已計算的有效 `delayMs` 覆蓋為 `null`，發布時 SHALL 帶出最新時間戳與有效 `delayMs`。

#### Scenario: 同視窗內雙邊成對更新合併為單筆發布
- **WHEN** 同一合約在微聚合視窗內依序收到買價／買量與賣價／賣量更新
- **THEN** 系統 MUST 將其合併為單筆完整 `[[bid],[ask],ts,delayMs]` 提早發布，避免先推單邊空盤口或同毫秒半套假倒掛

#### Scenario: 高頻連續更新不推遲 leading-edge 上限視窗
- **WHEN** 單邊於微聚合視窗內持續高頻收到多次更新
- **THEN** 計時器 MUST 維持自該視窗第一筆更新起算的固定上限時間並準時發布，不得無限延後

#### Scenario: 合法單邊報價於視窗結束後照常發布
- **WHEN** 某合約僅有一邊（例如僅有賣價賣量）更新且視窗內無另一邊更新
- **THEN** 系統 SHALL 於微聚合視窗結束時正常發布該單邊盤口

#### Scenario: 取消或替換訂閱後不發送殘留待發盤口
- **WHEN** 某訂閱在微聚合視窗等待期間被取消或重訂替換
- **THEN** 舊訂閱的待發任務 MUST 被取消且不得再向 `full_odbk_channel` 發布

#### Scenario: 重複收到相同延遲行情模式不將有效 delayMs 洗回 null
- **WHEN** 某訂閱已於延遲行情模式（如 `3`）計算出有效的 `delayMs`，之後再次收到相同模式的 `marketDataType(3)` 回調
- **THEN** 系統 MUST 保留原本有效的 `delayMs` 不得覆蓋為 `null`，後續推播的 `data[3]` MUST 維持該有效值

### Requirement: 無價格的 snapshot 結束不廣播空盤口
top 與選擇權 top 的 snapshot 結束時，若該訂閱尚未收到任何買價（bid）或賣價（ask），系統 MUST NOT 向 `full_odbk_channel` 廣播空盤口。若已收到至少一邊的買價或賣價，系統 SHALL 照常廣播盤口。

#### Scenario: 無買賣價時 snapshot 結束不廣播
- **WHEN** 某低流動性或休市合約的 top 或選擇權 top 尚未收到任何買價與賣價，接著收到 snapshot 結束回調
- **THEN** 系統 MUST NOT 向 `full_odbk_channel` 發布盤口訊息

#### Scenario: 已有買價或賣價時 snapshot 結束正常廣播
- **WHEN** 某 top 或選擇權 top 已收到買價或賣價，接著收到 snapshot 結束回調
- **THEN** 系統 SHALL 向 `full_odbk_channel` 發布盤口訊息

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
