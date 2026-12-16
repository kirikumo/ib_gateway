# Tasks

## 1. OMS 仍在掛的狀態清掉標籤

- [x] 1.1 在 `IBOrder.setStatus` 開頭，當狀態是 `OrderStatus.isActive()` 時先把 `extStatus` 與 `extMsg` 設成 `null`，再寫 `orderState` 與現有日誌。`Filled`、`Cancelled`、`ApiCancelled`、`Inactive`、`Unknown` 不清。不改 error 201 的 `setRejected`。驗證：JUnit 4 先 `setRejected` 再 `setStatus(Submitted)`，`toOMSJSON` 的 `status` 是 `Submitted` 且不含該原因；`setStatus(Inactive)` 與 `setStatus(Cancelled)` 之後 `status` 仍是 `Rejected` 且原因還在。測試不載入 `com.bitex.util.Redis`。

## 2. risk 把 rejected 寫回 open

- [x] 2.1 在 `RmOrderFeed.write` 套用 `leftOpen` 之前，僅當上一筆 `rmStatus` 是 `rejected`、這次 IB 狀態是 `PreSubmitted`、`PendingSubmit`、`Submitted` 或 `PendingCancel`、且 `build` 算出的剩餘大於 0 時，跳過蓋回與剩餘改 0，並走現有的先 `HSET` 再推送。`Inactive`、`Unknown`、`ApiPending`、`PreCancelled` 不寫回。上一筆是 `filled` 或 `cancelled` 不寫回。剩餘為 0 不寫回。不改 `RmClock`。驗證：`RmOrderFeedTest` 用 `MemoryRmStore`，先 `Rejected` 再 `Submitted` 且剩餘大於 0，`open` 有該 field、`status` 為 `new`、`remainedQty` 大於 0、`updateTimeMs` 較大；`Inactive`、剩餘 0、以及先 `Filled` 再 `Submitted` 都不寫回 `open`。`PendingCancel` 寫回且 `status` 為 `cancelling`。
- [x] 2.2 在 `doc/ibkr_risk_feed.md` 未完成單一節寫上同一條例外。驗證：該節能讀到「上一筆 `rejected` 之後，四個仍在掛狀態且剩餘大於 0 會寫回 `open`」，並寫明 `Inactive` 與 `Unknown` 不寫回、`filled` 與 `cancelled` 不重新進 `open`。
