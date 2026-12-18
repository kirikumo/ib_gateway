# Proposal

## Why

對照目前程式碼盤點 `doc/` 與既有 OpenSpec 主規格後，發現多處文件與規格已落後實作或寫法不一致（例如 `option_ask_computation.md` 仍保留已停用的 `tickAttrib == 1` 過濾、`ibkr_risk_feed.md` 漏寫重連需等當日成交回報結束、`ibkr_place_order_SOP.md` 尚未同步 201 改單拒絕恢復與 ScaleTrader 連結），同時手動 `REQ_EXECUTIONS` 使用獨立的 `TradeReportHandler` 而未查訂單快取，反而會把 `TradeReport:{account}` 裡已寫好的 ScaleTrader 子單 `orderRef` 蓋回母單字串。需要一次對齊文件、規格與手動成交查詢路徑。

## What Changes

- 修正手動 `REQ_EXECUTIONS` 的成交寫入路徑，讓它與重連自動成交查詢一樣從訂單快取解析對外鍵（衍生子單寫成 `母單orderRef@permId`），同時維持不觸發風控重連對帳。
- 同步更新 `option-ask-computation` 規格與 `doc/option_ask_computation.md`：移除 `tickAttrib == 1`（用賣價反推／排除用波動率推價格）的條件，對齊實際程式只過濾 `ASK_OPTION` / `DELAYED_ASK_OPTION` 且八個希臘值數值皆非 `Double.MAX_VALUE`。
- 同步更新 `rm-ibkr-risk-feed` 規格與 `doc/ibkr_risk_feed.md`：重連對帳條件補上「當日成交回報結束」、表格補上「對不上完結單但對得上當日成交回報 → `filled`」一列、餘額與摘要寫入前提補註「缺少無 `-S`/`-C` 後綴的 `NetLiquidation` 時不更新」、價格表收緊為僅對 `LMT` / `STP LMT` / `LOC` 取限價。
- 更新 `doc/ibkr_place_order_SOP.md`：補上 201 改單拒絕後由後續仍在掛狀態恢復的行為、修正期權 `{pair}` 格式為 `{C|P}`、更新 `IBGateway:Summary:{account}` 為連線後自動查詢、補充 `FIND_CONTRACTS` 24 小時快取命中時 `ibApiId=0`，並在 §3.1 / §3.3 / §4.1 / §6 / §12 / §13 加入 ScaleTrader／子單短註與 `doc/scale_trader_downstream.md` 連結。

## Capabilities

### New Capabilities

（無）

### Modified Capabilities

- `option-ask-computation`: 移除 `tickAttrib == 1` 過濾條件，只要是即時或延遲賣價計算且八個數值皆已算出即寫入 Ask key。
- `rm-ibkr-risk-feed`: 重連對帳條件補齊「當日成交回報結束」與僅對得上當日成交回報的 `filled` 路徑；限價類型白名單收緊為 `LMT`、`STP LMT`、`LOC`。
- `scaletrader-order`: 補齊手動 `REQ_EXECUTIONS` 寫入成交時也須對已存在快取的衍生子單使用對外鍵 `${parentOrderRef}@${childPermId}`，且仍不觸發重連對帳。

## Impact

- 程式碼：`src/main/java/com/avalok/ib/GatewayController.java`、`src/main/java/com/avalok/ib/handler/TradeReportHandler.java`（必要時在 `AllOrderHandler.java` 暴露唯讀查找方法），以及對應 JUnit 4 單元測試（不載入 `com.bitex.util.Redis`）。
- 文件：`doc/option_ask_computation.md`、`doc/ibkr_risk_feed.md`、`doc/ibkr_place_order_SOP.md`。
- 不修改 `src/main/java/com/ib/`，不改動 `OptionTopMktDataHandler` 或 `RmOrderBuilder` 的現有行為。
