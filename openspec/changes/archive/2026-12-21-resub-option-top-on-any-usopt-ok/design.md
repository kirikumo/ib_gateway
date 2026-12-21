# Design

## Context

見 proposal.md 的 Why，需求見 `specs/market-data-subscription/spec.md`。

目前 `GatewayController` 在 `2103`/`2108` 解析到 `usopt` 時設 `usoptDown = true`，並在 `2104` 檢查 `if (usoptDown && isUsoptFarm(errorCode, errorMsg))` 才呼叫 `resubscribeOptionTopOpenedBefore(System.currentTimeMillis())`。

檢視三天實機日誌（`2026-12-14`、`2026-12-15`、`2026-12-19`）確認兩件事：
1. 本地布林 `usoptDown` 無法可靠追蹤 TWS 端 `usopt` 是否閒置：行程在 `usopt` 已閒置時重啟（`12/15 14:18`）、`1100`→`1102` 恢復時場站清單少了 `usopt`（`12/15 20:18`）、或選擇權全退訂後 IB 未發 `2108`（`12/19 05:00`），都會讓 `usoptDown` 維持 `false`。
2. IB 僅在 `usopt` 由斷線或閒置轉為連通時才送出 `2104 OK:usopt`，正常串流期間不會重複發送。

## Goals / Non-Goals

**Goals:**
- 每次收到 `usopt` 的 `2104` 時，只要 `_optionTopTasks` 中存在 `subscribedAtMs() <= eventTimeMs` 的選擇權 top，即取消並重訂這些選擇權 top，並將 `SubTop` 寫回 `"1"`。
- 無符合條件的選擇權 top 時直接結束，不輸出重訂 info 日誌。
- 保留 `BaseIBController` 對 `2104` 的連線正常標記與 `usopt.nj` 的精確場站名稱區分。

**Non-Goals:**
- 不在 `usopt` `2104` 重訂外匯 top、股票 top 或 depth。
- 不改 `317`、`2103`、`2105`、`2108` 的全部重訂行為。
- 不改 `OptionTopMktDataHandler`、`SubTop`／`SubDepth` 鍵值、snapshot 加 stream 雙重請求或 `com.ib/`。
- 不新增去抖計時器與不新增測試。

## Decisions

1. **移除 `usoptDown` 狀態旗標，改以 `2104 OK:usopt` 事件本身直接觸發。**
   - 替代方案：保留 `usoptDown`，把初值改為 `true`，並在 `_postDisconnected()`、`1100`、不含 `usopt` 的 `1102` 時設回 `true`。
   - 不採用替代方案的原因：仍需解析 `1102` 場站清單，且當 TWS 在未發 `2103`/`2108`/`1100` 的情況下靜默讓 `usopt` 休眠時依然會漏接；反觀 `2104 OK:usopt` 本身就代表場站剛轉為可用，直接處理更單純且不會狀態脫鉤。
2. **簡化 `isUsoptFarm` 為僅判斷 `2104` 的 `OK:` 字尾（或改名 `isUsoptOk(String errorMsg)`）。**
   - `2103` 與 `2108` 不再需要判斷 `usopt` 來設定旗標，維持既有 `restartMarketData()` 即可。
   - 字尾仍採全名相等比對 `"usopt".equals(...)`，確保 `usopt.nj` 不會誤判。
3. **`resubscribeOptionTopOpenedBefore` 先收集符合 `h.subscribedAtMs() <= eventTimeMs` 的項目；若為空則直接返回。**
   - 原本在進入迴圈前就會無條件印 `Re-subscribe option top data opened before usopt OK`（例如 `12/19 13:18:21` 沒有任何選擇權在訂時也會印一行）。
   - 改為先篩選清單，若為空直接 `return`，有項目才印 info 並逐筆取消、重訂、寫回 `SubTop` `"1"`；可避免啟動與白天 `09:15`/`13:18` 沒有選擇權訂閱時產生誤導性日誌。
4. **不加時間去抖（cooldown）。**
   - `12/19 13:18` 的 `2103` → `2104` 間隔僅約 1.45 秒；實機日誌中也未見 IB 連續誤發兩則 `2104 OK:usopt`。不加去抖可避免擋掉短時間內真正的再次恢復。

## Risks / Trade-offs

- [若極端情況下 IB 在選擇權串流中連發兩則 `2104 OK:usopt`] → 僅重訂當下 `_optionTopTasks`（通常數十張選擇權），不影響外匯、股票與 depth，代價低且可接受。
- [Redis 指令執行緒與 IB 回調執行緒交錯] → 沿用現有先複製 `_optionTopTasks.values()` 再篩選與逐筆取消重訂的做法，不引入新鎖。

## Migration Plan

單檔部署 `GatewayController.java`，無 Redis 資料或外部設定遷移需求。回滾直接還原該檔即可。
