# Proposal

## Why

2026-12-23 至 2026-12-24 美股實測發現，帳戶持倉寫入 `RM:IBKR:{account}:balance` 時，所有期權與期貨部位的 `pair` 均為 `null` 且 map key 退回 `{exchange}:{secType}:conid:{conId}`，導致風控端查不到多頭持倉而將平倉賣單當作新開空單全額凍結。根因為 IB `updatePortfolio` 回報僅填寫 `Contract.lastTradeDateOrContractMonth`（8 碼 `yyyyMMdd`，如 `"20261223"`）而不填 `Contract.lastTradeDate`（維持 `null`），而 `RmPair.pair(Contract)` 僅讀取 `c.lastTradeDate()`。

## What Changes

- 修正 `RmPair` 的期貨／期權日期解析邏輯：優先使用 8 碼 `Contract.lastTradeDate()`；若缺失，則由 `Contract.lastTradeDateOrContractMonth()` 提取首段日期（去除時間／時區尾碼）並同樣嚴格驗證為 8 碼 `yyyyMMdd`（6 碼合約月如 `"202607"` 仍回傳 `null`，不使用 `realExpirationDate`）。
- 修正 `RmOrderFeed.onLive()`：建立或更新訂單合約時，若 `detailByConId` 已快取該 `conId` 的合約明細，立即套用 `applyDetails` 補齊 `primaryExch`、真實 `exchange` 與 8 碼日期，避免「先查合約詳情（進 24 小時快取）後下單」導致 `RM:IBKR:{account}:order`／`open` 缺少 `exchange` 或 `pair`。
- 同步更新 `RmOrderFeed.applyDetails` 在合併合約明細時保留有效 8 碼日期，並同步更新 `rm-ibkr-risk-feed` 規格與 `doc/ibkr_risk_feed.md` 說明。

## Capabilities

### New Capabilities
<!-- 無新增能力 -->

### Modified Capabilities
- `rm-ibkr-risk-feed`: 明確規範期貨／期權的 8 碼 `lastTradeDate` 可由 `Contract.lastTradeDate` 或帶 8 碼日期的 `Contract.lastTradeDateOrContractMonth` 取得（仍排除 6 碼合約月與 `realExpirationDate`），且訂單進入風控佇列時應立即套用已快取的同 `conId` 合約明細，確保 `RM:IBKR:{account}:balance` 與 `order`／`open` 正確寫出 `pair` 與 `exchange`。

## Impact

- 受影響程式碼與文件：
  - `src/main/java/com/avalok/ib/rm/RmPair.java`（新增 `contractYmd(Contract)` 並用於 `FUT`/`OPT`/`FOP` `pair()`）
  - `src/main/java/com/avalok/ib/rm/RmOrderFeed.java`（`onLive` 套用已快取的 `detailByConId`、`applyDetails` 同步保留 `contractYmd`）
  - `doc/ibkr_risk_feed.md`（補充 8 碼 `lastTradeDateOrContractMonth` 來源說明）
- 不修改 `src/main/java/com/ib/` 官方程式碼；不變更 Redis key schema，完全向後相容並直接修復現有 `pair: null` 缺陷。
