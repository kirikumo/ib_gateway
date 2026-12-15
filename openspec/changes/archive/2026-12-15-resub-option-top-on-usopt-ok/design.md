# Design

## Context

見 proposal.md 的 Why。行為見 `specs/market-data-subscription/spec.md`。

`GatewayController.message` 對 317、2103、2105、2108 呼叫 `restartMarketData()`，那會取消並重訂全部 depth、全部 top、全部選擇權 top。2104 目前落到 `BaseIBController`：設 `latestMsgIsOkay`，並 `_markTWSServerConnected(false)`，不重訂。309 的註解是同時有效的 depth 上限為 3。309 會把該筆 depth 從 `_depthTasks` 移除，不改 `SubDepth`。

2026-12-14 的訊息字尾是場站名。2103 是 `Market data farm connection is broken:`，2104 是 `Market data farm connection is OK:`，2108 是 `Market data farm connection is inactive but should be available upon demand.`。`usopt` 與 `usopt.nj` 是兩個場站。

`SUB_TOP_MARK` 進 `subscribeTopDataAndMarkHost`。選擇權進 `_optionTopTasks`，外匯與股票進 `_topTasks`。兩邊都是先送 snapshot handler（不進 map），再送 streaming handler。`SUB_ODBK_MARK` 進 `_depthTasks`。

## Goals / Non-Goals

**Goals:**

- `usopt` 從 2103 或 2108 進入第一次 2104 時，只重訂該時刻之前已經放進 `_optionTopTasks` 的選擇權 top。
- 重訂後選擇權 top 寫回 `SubTop` `"1"`，並清掉中斷狀態。
- 2104 的連線正常標記維持現在的 `super.message` 行為。

**Non-Goals:**

- 不在這次 2104 取消或重送外匯 top、股票 top 與 depth，不改 309 對 `SubDepth` 的處理。
- 不記中斷開始時間。2103／2108 的全部重訂會刷新選擇權的送出時間，下限沒有可濾的訂閱。
- 不依「多久沒有 tick」重訂或改旗標。流動性低時報價可以長時間不變。
- 不改 317、2103、2105、2108 的全部重訂。
- 不把 `usopt.nj` 當成 `usopt`。
- 不改 snapshot 加 stream 的雙重請求，不改 `com.ib/`，不新增測試。

## Decisions

1. **場站名用固定前綴的剩餘字串，全名相等才算 `usopt`。** 2103／2104 拿冒號後的整段，2108 拿 `demand.` 後的整段。`usopt.nj` 的字串包含 `usopt`，用包含或前綴比對會誤傷。其他場站的 2104 不改狀態、不重訂。
2. **只記 `usopt` 一個布林，初值是未中斷。** 解析後的場站是 `usopt` 且代碼是 2103 或 2108 時設為中斷。`usopt` 的 2104 若是中斷，先清掉再重訂；若不是中斷，不重訂。行程啟動後的第一個 2104 因此不會重訂。連續第二個 2104 也不會。
3. **2103／2108 仍先跑現有的 `restartMarketData()`，再把 `usopt` 標成中斷。** 斷線當下的全部重訂含外匯、股票與 depth，是在場站還沒恢復時送出的。隨後的 2104 只再訂選擇權 top。不記中斷開始時間：全部重訂會把當時選擇權的送出時間刷新成早於隨後的 2104，中斷期間新訂的選擇權也早於該 2104。
4. **送出時間只記在選擇權 top 的 streaming handler 上，於建構時寫入。** `OptionTopMktDataHandler` 寫。snapshot handler 也有這個時間，但只有 streaming handler 進 `_optionTopTasks`。`TopMktDataHandler` 與 `DeepMktDataHandler` 不加這個欄位。2104 一開始先清掉中斷、記下事件時間，並複製 `_optionTopTasks`，只重訂送出時間不大於該事件時間的那些。不複製 `_topTasks` 或 `_depthTasks`。重訂迴圈新建的 handler 不在這份複本裡。同一毫秒算「之前」。
5. **重訂只走選擇權 top 那一圈，不走 `subscribeTopDataAndMarkHost`。** `subscribeTopData(contract, 1.0)`，然後 `cacheSubKey(CACHE_SUB_TOP_KEY, jobKey, "1")`。訂閱者集合留著。
6. **2104 先呼叫 `super.message`，再做上面的判斷。** `BaseIBController` 對 2104 設 `latestMsgIsOkay` 並 `_markTWSServerConnected(false)`。跳過 `super` 會讓這則訊息不再算連線正常。處理完就 `break`，不要再落到 default 去當錯誤轉發。
7. **日誌用一句和「Re-subscribe all option top data」不同的 info。** 這句只講選擇權 top。不逐筆印 tick。

## Risks / Trade-offs

- [2103 到 2104 之間，選擇權 top 會被訂兩次] → 第一次是現有的全部重訂，第二次才是場站恢復後的選擇權 top。只發生在 `usopt` 自己的 2103／2108。外匯、股票與 depth 只有第一次。
- [Redis 指令執行緒和 IB 回調執行緒會交錯] → 與現有 `restartMarketData` 相同：先複製陣列再逐筆取消重訂，不加新鎖。
- [恢復後某條 ticker 自己停住，且沒有新的 2103／2108] → 旗標維持 `"1"`，不重訂。這是不做靜默門檻的結果。
- [309 仍不改 `SubDepth`] → 這次不改。2104 不重送 depth，就不在這條路徑上新製造 309。

## Migration Plan

部署新程式後，記憶體裡的 `usopt` 狀態從「未中斷」開始。啟動當下的 2104 不重訂。回滾是還原 `GatewayController` 與選擇權 top handler 上的送出時間。沒有 Redis 資料要遷移。

## Open Questions

無。
