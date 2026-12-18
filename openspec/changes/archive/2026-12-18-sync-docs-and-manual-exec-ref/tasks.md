# Tasks

## 1. 手動 REQ_EXECUTIONS 套用子單對外鍵

- [x] 1.1 在 `AllOrderHandler` 抽出 `resolveExecutionOrderRef(Execution)` 並由 `AllOrderHandler.tradeReport` 共用；讓 `TradeReportHandler` 支援注入 `Function<Execution, String>`（以及標記 `Test only` 的 `TradeWriter` 建構子，正式路徑維持寫入 Redis）；在 `GatewayController` 的 `REQ_EXECUTIONS` 分支改傳 `new TradeReportHandler(orderCacheHandler::resolveExecutionOrderRef)`，且不呼叫 `rmFeed.onExecutionsEnded()`。新增 JUnit 4 測試（不載入 `com.bitex.util.Redis`）驗證：已快取子單寫成 `母單orderRef@permId`、未知訂單保留原 `execution.orderRef()`，且 `tradeReportEnd()` 不觸發風控對帳。驗證：使用 Java 17 以上執行 `mvn test`，新增與既有測試全部通過。

## 2. 同步 `doc/` 文件

- [x] 2.1 更新 `doc/option_ask_computation.md`：移除「用賣價反推」與「用波動率去推價格」的 `tickAttrib == 1` 過濾敘述，對齊實際條件（`ASK_OPTION` / `DELAYED_ASK_OPTION` 且八個希臘值數值皆已算出）。驗證：檢查全文不再出現用波動率推價格被排除的說法，且與 `OptionTopMktDataHandler.tickOptionComputation` 一致。
- [x] 2.2 更新 `doc/ibkr_risk_feed.md`：重連對帳條件補上「與當日成交回報」都結束、表格補「對不上完結單但對得上當日成交回報 → `filled`」一列、餘額與摘要寫入前提補註「缺少無 `-S`/`-C` 後綴的 `NetLiquidation` 時不更新」、價格表 `LOC` 一列收緊為僅列 `LOC`。驗證：逐條對照 `RmOrderFeed.java`、`RmOrderBuilder.java`、`RmAccountFeed.java` 確認無矛盾。
- [x] 2.3 更新 `doc/ibkr_place_order_SOP.md`：補上 201 改單拒絕後由後續仍在掛狀態恢復的行為（§3.4 / §6 / §7）、修正期權 `{pair}` 格式為 `{C|P}` 並區分輸入 `right` 為 `Call`/`Put`（§3.2）、更新帳戶摘要為連線後自動訂閱並隨更新刷新（§8.3 / §13）、補 `FIND_CONTRACTS` 24 小時快取命中時 `ibApiId=0`（§9.2），以及在 §3.1 / §3.3 / §4.1 / §6 / §12 / §13 加入 ScaleTrader／子單短註並連結到 `doc/scale_trader_downstream.md`。驗證：逐項核對上述章節與 `IBOrder.java`、`IBContract.java`、`GatewayController.java`、`AllOrderHandler.java` 一致。
