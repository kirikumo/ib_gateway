# Proposal

## Why

改單被 IB 以 error 201 拒絕時，原單常常仍在掛。gateway 會把這次改單標成 `Rejected`，OMS 與 risk feed 都先收成終態。之後 IB 再回 `Submitted` 時，舊的 OMS 物件仍寫出 `Rejected`，risk feed 也把這筆蓋回 `rejected` 且剩餘為 0，已掛上的價量進不了下游。

## What Changes

- IB 之後回報仍在掛的狀態時，OMS 改用這次的 IB 狀態，清掉 gateway 先前自行標上的 `Rejected` 或 `Cancelled` 與原因。
- 沒有新的 error 時，同一張舊單物件不再把先前的 `Rejected` 寫進 OMS。
- risk feed 在上一筆是自行留下的 `rejected`、而這次 IB 狀態仍在掛且剩餘大於 0 時，把該單寫回 `RM:IBKR:{account}:open`。`Submitted`、`PreSubmitted`、`PendingSubmit` 寫 `new`；`PendingCancel` 寫 `cancelling`。剩餘用這次算出的數量，不改成 0。
- error 201 當下仍可先推一筆 `Rejected`。蓋過它的是下一筆仍在掛的回報。
- 新單若被 201 拒絕且後面沒有仍在掛的狀態，維持 `Rejected`。已成交或已取消的單不因晚到回報重新進 open。

## Capabilities

### New Capabilities

- `oms-order-status`: OMS 訂單 JSON 的 `status` 與 `extMsg` 何時沿用 gateway 標籤、何時改跟 IB 的 order status。

### Modified Capabilities

- `rm-ibkr-risk-feed`: 連線期間已推出 `rejected` 的單，遇到仍在掛且剩餘大於 0 的回報時寫回 `open`。`filled` 與 `cancelled` 的終態不變。

## Impact

- `IBOrder.setStatus`、`toOMSJSON` 所用的 `extStatus` / `extMsg`。`SingleOrderHandler` 與 `AllOrderHandler` 的 `orderStatus` 都走 `setStatus`。
- `AllOrderHandler` 的 error 201 仍呼叫 `setRejected` 與 `rmLive("Rejected")`。本變更不改這次呼叫。
- `RmOrderFeed.write`。`openOrder` 的 `onLive` 與 `orderStatus` 的 `rmLive` 都經過這裡。
- OMS 頻道 `URANUS:*:O_channel` 與 risk 頻道 `RM:IBKR:{account}:order`、hash `RM:IBKR:{account}:open`。
- `doc/ibkr_risk_feed.md` 要補上這條例外，避免與規格矛盾。
- 不改 risk 程序、不讀 `URANUS`、不改「同一組 edit 參數不重送」的回覆快取。不改 `src/main/java/com/ib/`。
