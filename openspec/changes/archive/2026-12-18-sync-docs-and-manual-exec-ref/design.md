# Design

## Context

見 `proposal.md` 的 Why。手動 `REQ_EXECUTIONS` 在 `GatewayController.java` 中每次會建立新的 `TradeReportHandler()` 並呼叫 `_apiController.reqExecutions(new ExecutionFilter(), new TradeReportHandler())`，刻意不共用 `AllOrderHandler` 的 `tradeReportEnd()`，以避免手動查詢提早觸發 `RmOrderFeed.onExecutionsEnded()`。但 `TradeReportHandler` 沒接上 `AllOrderHandler` 的訂單快取，直接寫入 `execution.orderRef()`，導致 ScaleTrader 衍生子單在手動查詢時會被覆寫成母單字串。

此外，`OptionTopMktDataHandler`、`RmOrderBuilder`、`RmOrderFeed`、`RmAccountFeed`、`IBOrder` 與 `AccountSummaryHandler` 的實際行為已穩定上線，本次不改動這些類別，只把三份 `doc/` 文件與三份 OpenSpec 規格對齊現行行為。

## Goals / Non-Goals

**Goals:**

- 讓手動 `REQ_EXECUTIONS` 與重連自動 `reqExecutions` 共用同一套 `orderRef` 解析規則（已快取或正在處理的衍生子單寫成 `母單orderRef@permId`，未知訂單回退 `execution.orderRef()`）。
- 維持手動 `REQ_EXECUTIONS` 不觸發 `RmOrderFeed.onExecutionsEnded()`。
- 讓 `TradeReportHandler` 的 `orderRef` 解析與寫入可在不載入 `com.bitex.util.Redis` 的情況下以 JUnit 4 驗證。
- 把 `doc/option_ask_computation.md`、`doc/ibkr_risk_feed.md`、`doc/ibkr_place_order_SOP.md` 完整對齊現行程式。

**Non-Goals:**

- 不改動 `OptionTopMktDataHandler`（不加回 `tickAttrib == 1`）、不改動 `RmOrderBuilder` 限價白名單。
- 不將手動 `REQ_EXECUTIONS` 改為推播或更新 `RmOrderFeed` 的 `execs` / `onCommission`。
- 不修改 `src/main/java/com/ib/`，不把 11 個 ScaleTrader 欄位完整複製進 `doc/ibkr_place_order_SOP.md`（改採短註＋連結到 `doc/scale_trader_downstream.md`）。

## Decisions

1. **在 `AllOrderHandler` 抽出唯讀的 `resolveExecutionOrderRef(Execution)`，由 `TradeReportHandler` 透過函式介面注入。**
   - 做法：`AllOrderHandler.resolveExecutionOrderRef(Execution)` 重用現有的 `findExecOrder(execution)`：若找到訂單且 `execOrder.orderRef() != null` 則回傳對外鍵，否則回傳 `execution.orderRef()`。`AllOrderHandler.tradeReport()` 也改叫同一個方法，確保單一事實來源。
   - `GatewayController` 處理 `REQ_EXECUTIONS` 時傳入 `new TradeReportHandler(orderCacheHandler::resolveExecutionOrderRef)`。
   - 替代方案：讓 `REQ_EXECUTIONS` 直接傳 `orderCacheHandler` 當 handler。不採用原因：`AllOrderHandler.tradeReport()` 還會送 `rmFeed.onExecution()` 並在 `tradeReportEnd()` 檢查 `_execRequested`，把手動查詢混進重連狀態機反而增加耦合與誤觸發風險。

2. **在 `TradeReportHandler` 加入套件內可見的測試用 `TradeWriter` 建構子。**
   - 理由：`com.bitex.util.Redis` 一被載入就會依環境變數建立連線池，測試必須避免載入。正式路徑建構子仍直接呼叫 `Redis.exec(...)`；測試用建構子以英文註解標明 `Test only` 並點出正式建構子（沿用 `AccountMVHandler` / `AccountSummaryHandler` 既有慣例）。
   - 維持 Java 14 語法（不使用 `record`）。

3. **`doc/ibkr_place_order_SOP.md` 與 `doc/scale_trader_downstream.md` 採「主文件短註＋專題連結」分工。**
   - SOP 只在 §3.1 / §3.3 / §4.1 / §6 / §12 / §13 補上關鍵約束（`orderRef` 不可含 `@`、子單鍵與 `parentId`/`parentPermId`、`PLACE_ORDER`／`EDIT_ORDER` 支援 ScaleTrader 欄位）並指向 `scale_trader_downstream.md`，避免同一份 11 欄位表在兩份文件間再次飄移。

## Risks / Trade-offs

- [手動 `REQ_EXECUTIONS` 呼叫當下，某張子單尚未進 `AllOrderHandler` 快取] → 與 `AllOrderHandler` 行為一致，先保留 `execution.orderRef()`，不掛起、不另造鍵；等子單進快取後再次重播（重連或手動 `REQ_EXECUTIONS`）即會改寫為子單對外鍵。
- [`doc/ibkr_place_order_SOP.md` 篇幅大，容易漏改交叉參照] → 依章節逐一核對 §3.1、§3.2、§3.3、§3.4、§4.1、§6、§7、§8.3、§9.2、§12、§13，並在 tasks.md 列出具體核對點。
