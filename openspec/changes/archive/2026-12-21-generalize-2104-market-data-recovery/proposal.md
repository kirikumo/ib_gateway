# Proposal

## Why

目前系統僅在收到 `usopt` 場站的 `code:2104` 時重訂選擇權 top，然而不能假設任何市場都存在常駐訂閱來維持場站連線；任何行情場站（如 `usfarm`、`usfarm.nj`、`hfarm`、`afarm`、`cafarm`、`eufarm`、`jfarm`、`cashfarm`、`usfuture`、`usopt.nj`）都可能因閒置或重啟處於休眠，並在首筆訂閱喚醒場站時停在無報價狀態，直到無關的斷線事件才意外恢復。此外，將 `2104` 恢復推廣到全部場站後，也必須解決多場站連發 `2104` 的重訂風暴、背景重訂與退訂間的併發狀態錯亂、重訂後 `reqId` 錯誤映射遺失，以及低流動性／休市標的在 `tickSnapshotEnd` 廣播空盤口的問題，以確保對交易系統分發行情的穩定性與各狀態正確性。

## What Changes

- **推廣 `2104` 恢復至所有行情場站（確定性資產分區 + 安全退路）**：
  - 取代原本僅限 `usopt` 場站的重訂規則。依 `2104` 的場站名稱採確定性資產分區：`usopt`／`usopt.nj` 僅重訂選擇權 top；`cashfarm` 僅重訂 `CASH` top；`usfuture` 僅重訂 `FUT` top 與 `FOP` 選擇權 top；其他所有場站（包含各地股指場站與任何未知／新增場站）一律安全退回重訂全部 top 與選擇權 top。
  - `_depthTasks` 維持不因 `2104` 重訂，避免觸發 IB 最多 3 筆 depth 訂閱上限（`code:309`）。
- **補齊 `TopMktDataHandler` 訂閱時間戳並加入短視窗合併（Debounce）**：
  - `TopMktDataHandler` 記錄 `subscribedAtMs`，與 `OptionTopMktDataHandler` 一致。
  - 短時間內連續收到的多個 `2104`（例如每日 TWS 自動重連連發 8–9 個場站）合併於單一短視窗後批次重訂，僅重訂送出時間早於或等於該批次最新 `2104` 時間的目標訂閱；無符合目標時安靜略過。
- **重訂併發保護與 `reqId` 錯誤狀態同步**：
  - 對 top／選擇權 top 的訂閱、退訂與重訂狀態操作加鎖保護；重訂前驗證該合約目前仍指向同一個 handler 實例且仍有活躍訂閱者（`_topShareHost` 非空），避免背景重訂復活已退訂合約或覆蓋新訂閱。
  - 每次自動重訂（包含 `2104` 與 `restartMarketData`）後同步更新 `apiIdReqDataMap` 與 `subDataTopKeyMap`（及 `subDataDepthKeyMap`），使重訂後若收到 `354`／`10089` 權限錯誤仍能正確將 `IBGateway:SubTop`／`SubDepth` 寫為 `"2"`。
- **避免 `tickSnapshotEnd` 廣播空盤口**：
  - `TopMktDataHandler` 與 `OptionTopMktDataHandler` 在 `tickSnapshotEnd()` 僅於已收到至少一邊價格（bid 或 ask 具有 `"p"`）時才廣播 `full_odbk_channel`，避免重訂低流動性或休市標的時對下游發出空盤口 `[[{}],[{}]]`。

## Capabilities

### New Capabilities

（無新增 capability）

### Modified Capabilities

- `market-data-subscription`: 將 `2104` 重訂行為由僅限 `usopt` 推廣至所有行情場站（確定性資產分區 + 安全退路 + 短視窗合併），維持 depth 排除於 `2104` 之外；規範重訂期間的併發一致性與 `reqId` 錯誤映射更新；並規範 `tickSnapshotEnd` 不對下游廣播無價格的空盤口。

## Impact

- Affected code:
  - `src/main/java/com/avalok/ib/GatewayController.java`
  - `src/main/java/com/avalok/ib/handler/TopMktDataHandler.java`
  - `src/main/java/com/avalok/ib/handler/OptionTopMktDataHandler.java`
- Affected specs:
  - `openspec/specs/market-data-subscription/spec.md`
- External behavior / Redis & TWS impact:
  - Redis `IBGateway:SubTop:{gw}` 與 `IBGateway:SubDepth:{gw}` 在重訂後收到 `354`/`10089` 時能維持狀態正確。
  - Redis `full_odbk_channel` 不再因無價格的 snapshot 結束而收到空盤口 `[[{}],[{}]]`。
  - TWS 連線在 `09:15` 多場站連發 `2104` 時不再觸發連鎖重訂風暴。
