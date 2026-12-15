# Tasks

## 1. top 的送出時間

- [x] 1.1 在 `OptionTopMktDataHandler` 加上送出時間，於建構時寫入 `System.currentTimeMillis()`，並提供讀取方法。`subscribeTopData` 放進 `_optionTopTasks` 的是 streaming handler，沿用這個時間。`TopMktDataHandler` 與 `DeepMktDataHandler` 不加這個欄位。不改 snapshot 加 stream 的雙重請求，不改 `com.ib/`。註解若需要，用英文，只寫原因。驗證：讀建構與 `subscribeTopData`，進 `_optionTopTasks` 的 handler 在 `put` 之前時間已寫入，外匯 top 與 depth handler 沒有這個欄位。

## 2. usopt 恢復時重訂 top

- [x] 2.1 在 `GatewayController` 解析場站名：2103 與 2104 取 `broken:` 或 `OK:` 之後的整段，2108 取 `demand.` 之後的整段，與 `usopt` 全名相等才算。`usopt.nj` 不算。加一個初值為未中斷的 `usopt` 狀態。驗證：用 2026-12-14 的四句對照，`broken:usopt`、`OK:usopt`、`demand.usopt` 為真，`OK:usopt.nj` 與 `broken:hfarm` 為假。
- [x] 2.2 `message` 的 2103 與 2108 仍先呼叫現有 `restartMarketData()`。只有解析結果是 `usopt` 時，在那之後把狀態設為中斷。317 與 2105 的全部重訂不動，也不改這個狀態。不新增依 tick 靜默改 `SubTop`、`SubDepth` 或重訂的路徑。不改 309。驗證：讀 `message` 的 switch，這四個代碼仍各呼叫一次 `restartMarketData()`，且只有 `usopt` 的 2103／2108 會設中斷。
- [x] 2.3 新增 2104 分支：先呼叫 `super.message`，再在狀態為中斷且場站是 `usopt` 時先清掉中斷。記下事件時間，只複製當時的 `_optionTopTasks`，不複製 `_topTasks` 或 `_depthTasks`。送出時間不大於該時間的選擇權 top 才重訂：`unsubscribeTopData`、`subscribeTopData(contract, 1.0)`、`cacheSubKey(CACHE_SUB_TOP_KEY, jobKey, "1")`。不取消外匯或股票 top，不呼叫 `unsubscribeDepthData`、`subscribeDepthData`，不寫 `CACHE_SUB_DEPTH_KEY`。不走 `subscribeTopDataAndMarkHost`。日誌用一句與 `Re-subscribe all option top data` 不同的 info，並看得出只含選擇權 top。處理完 `break`，不要落到 default。其他場站的 2104、以及未中斷時的 `usopt` 2104，只做 `super.message`。驗證：對照 spec 的選擇權會重訂、外匯與 depth 不被這次 2104 取消、第二次 2104、`usopt.nj`、啟動後第一個 2104，以及 2104 不把旗標寫成 `"2"`。既有 `"1"`／`"2"`／刪除寫入點與 309 分支沒有被改成靜默邏輯。
- [x] 2.4 用 Java 17 以上執行 `mvn -DskipTests compile`。驗證：結束碼為 0。
