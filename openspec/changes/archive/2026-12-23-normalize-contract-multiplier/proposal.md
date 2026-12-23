# Proposal

## Why

新版 IB API Protobuf 解碼器將 `Contract.multiplier` 以浮點數轉成字串（如 `"100.0"`、`"50.0"`），導致 `IBContract` 產出的 `pair` 與 Redis 鍵名（`URANUS:*`、`IBGateway:Contract:*`、`IBGateway:ReqIdContract:*`）帶有 `.0`，與已去除尾零的風控鍵 `RM:IBKR:*`（`"100"`）不一致，造成下游以 `pair` 比對 `RM:IBKR:{account}:balance` 持倉時查無部位，且傳入 `"100"` 與 `"100.0"` 的合約比對可能不相等。此外，`RmPair` 目前以 `%.1f` 格式化選擇權 `strike`，會將兩位小數行權價（如 `100.25`）四捨五入成 `100.3`，造成精度失真且與 `IBContract.pair()` 不一致。下游已確認同意在盤前同步切換。

## What Changes

- **BREAKING**：在 `IBContract` 設定 `multiplier` 時統一執行數值去尾零正規化（例如 `"100.0"` → `"100"`、`"50.0"` → `"50"`、`"0.10"` → `"0.1"`、`"1.0"` → `"1"`，且不使用科學記號），使 `pair()`、`toJSON()`、`equals()`、`hashCode()`、`matchFullDetails()` 以及所有 `URANUS:*`、`IBGateway:Contract:*`、`IBGateway:ReqIdContract:*`、`IBGateway:SubTop:*`、`IBGateway:SubDepth:*`、`IBGateway:{account}:balance` 的乘數字串與 `RM:IBKR:*` 保持一致。
- 在 `RmPair` 將選擇權 `strike` 格式化規則由「固定一位小數（`%.1f`）」改為「至少一位小數、去除多餘尾零並保留有效小數位」（如 `150` → `"150.0"`、`150.5` → `"150.5"`、`100.25` → `"100.25"`），消除 `.25`/`.75` 等行權價的四捨五入失真，與 `IBContract.pair()` 對齊並同步更新規格與文件。
- 保留既有的 `FUT` 乘數為 `1` 省略 `@1` 行為，不修改 `src/main/java/com/ib/` 官方程式碼。

## Capabilities

### New Capabilities
- `contract-multiplier`: 定義 `IBContract` 乘數字串的去尾零正規化、非數值／空值保留，以及合約建構、序列化、`pair` 組成與跨格式（`"100.0"` 與 `"100"`）比對的一致性規範。

### Modified Capabilities
- `rm-ibkr-risk-feed`: 調整 `OPT`／`FOP` `pair` 中的 `strike` 格式化規定，由固定一位小數改為至少一位小數且保留有效小數位（不四捨五入截斷）。

## Impact

- 受影響程式碼與文件：
  - `src/main/java/com/avalok/ib/IBContract.java`（覆寫 `multiplier(String)` 並新增 `normalizeMultiplier(String)`）
  - `src/main/java/com/avalok/ib/rm/RmPair.java`（以 `strikeToken(double)` 取代 `String.format(Locale.US, "%.1f", ...)`）
  - `doc/ibkr_risk_feed.md`（同步更新 `strike` 格式說明）
- 不修改 `src/main/java/com/ib/` 官方程式碼。
- **切換需求**：部署新版 Gateway 時須於盤前清理 Redis 舊的 `IBGateway:Contract:*`（含 `@100.0`／`@50.0` 等）快取，並由下游於盤前同步重啟策略與服務。
