# Design

## Context

見 proposal.md 的 Why。`extStatus` 一旦被 `setRejected` 或 `setCancelled` 設上，`setStatus` 不清它，`toOMSJSON` 就一直寫標籤。`RmOrderFeed.write` 在 `leftOpen` 之後把後來的狀態蓋回上一筆終態，並把 `remainedQty` 改成 0。`OrderStatus.isActive()` 只有 `PreSubmitted`、`PendingSubmit`、`Submitted`、`PendingCancel`。`Inactive` 與 `Unknown` 在 risk 對應裡會變成 `new`，但這次不用它們解開 `rejected`。

## Goals / Non-Goals

**Goals:**

- 仍在掛的 order status 讓 OMS 與 risk 都改跟這次回報。
- error 201 當下的那一筆 `Rejected` 保持原樣。

**Non-Goals:**

- 不依錯誤文字辨識 `Modify Mismatch`。
- 不改 201 的 `setRejected` 與 `rmLive("Rejected")`。
- 不改 `RmClock`、佣金路徑、重連對帳，以及 edit 回覆快取。

## Decisions

### 1. 在 `setStatus` 開頭清標籤

這次狀態是 `isActive()` 時，先把 `extStatus` 與 `extMsg` 設成 `null`，再寫 `orderState`，再印現有那行日誌。兩個 handler 都是先 `setStatus` 再寫 OMS，所以舊物件與 `openOrder` 新物件的 OMS 會一致。

`Filled`、`Cancelled`、`ApiCancelled`、`Inactive`、`Unknown` 不清。201 與 202 的處理函式仍直接標籤並寫 OMS，不經過這次清除。

考慮過只在原因含 `Modify Mismatch` 時清。不採用，因為標籤是否該退讓看的是下一筆 IB 狀態，不是原因文字。

### 2. 只在 `write` 裡跳過 `leftOpen`

`build` 完成後、套用 `leftOpen` 之前判斷。三項都成立才跳過蓋回與剩餘改 0：

- 上一筆推出的 `live.rmStatus` 是 `rejected`
- 這次 IB 狀態是那四個仍在掛的狀態，不是已經映射成 `new` 的 `Inactive`、`Unknown`、`ApiPending`，也不是 `PreCancelled`
- `build` 算出的 `remainedQty` 大於 0

接著走現有的「先 `HSET` 再推送」分支，`leftOpen` 改回 false。剩餘沿用 `build` 的結果。`openOrder` 傳入的剩餘常是無效值，`build` 會用委託量減成交量，不另讀回呼參數。

上一筆是 `filled` 或 `cancelled` 時維持蓋回。`updateTimeMs` 仍用 `RmClock`；hash 刪掉之後，時鐘記憶仍能讓下一筆更大。

考慮過在 201 當下就不推 `rejected`。不採用。下游要的是下一筆仍在掛的回報蓋過它。

### 3. 契約寫回現有文件

在 `doc/ibkr_risk_feed.md` 的未完成單一節加這條例外。不另開一份文件。

## Risks / Trade-offs

- [201 仍先推一筆 `rejected`] → 下一筆仍在掛的回報再寫回 `open`。下游要能依較新的 `updateTimeMs` 蓋過。
- [`Inactive` 不解開標籤] → 盤後仍掛著、狀態卻是 `Inactive` 的單會停在 `Rejected`。這是約定的範圍。
- [`openOrder` 當下委託量還沒齊，剩餘算成 0] → 這一筆不寫回；隨後帶剩餘的 `orderStatus` 仍走 `write`，可以寫回。
- [已標 `Cancelled` 之後又收到 `Submitted`] → 標籤會被清掉，OMS 與 risk 改跟 `Submitted`。與「仍在掛的回報蓋過自行標籤」同一條規則。

## Migration Plan

只部署 gateway。不遷移 Redis。上線前已標成 `rejected`、IB 仍在掛的單，要等下一筆仍在掛的 order status 才寫回。回滾是還原這次程式；已寫回 `open` 的單留到下一筆終態再刪。

## Open Questions

無。
