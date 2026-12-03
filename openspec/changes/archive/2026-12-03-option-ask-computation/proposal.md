# Proposal

## Why

`OptionTopMktDataHandler.tickOptionComputation` 現在把模型價希臘值寫進 `URANUS:{exchange}:{pair}:{gw}:Computation:Model`，賣價那組被明確丟掉。賣價消失或尚未算出時，IB 的 `-1` / `-2` 會變成 `Double.MAX_VALUE` 並整包覆蓋上一筆。這組 Redis 還沒有讀者，可以一次改成只要賣價、且數字齊全的那一筆。

## What Changes

- 只在 `ASK_OPTION` 或 `DELAYED_ASK_OPTION`、`tickAttrib == 1`、且八個數值都不是 `Double.MAX_VALUE` 時，寫入 `URANUS:{exchange}:{pair}:{gw}:Computation:Ask`。TTL 維持 2764800 秒。
- JSON 含 `impliedVol`、`delta`、`optPrice`、`pvDividend`、`gamma`、`vega`、`theta`、`undPrice`、`updateTime`、`live`。`live` 在 `ASK_OPTION` 為 true，在 `DELAYED_ASK_OPTION` 為 false。不含最後成交時間。
- 條件不符的回呼不寫 Redis，保留上一筆完整內容。
- 停止寫入 `:Computation:Model`。已存在的 Model key 不主動刪除，留給原本的 TTL。
- `LAST_OPTION` / `DELAYED_LAST_OPTION` 更新記憶體希臘值的路徑維持現狀。

## Capabilities

### New Capabilities

- `option-ask-computation`: 選擇權 top 行情把賣價反推、且八個數字都齊的希臘值寫入 Redis；不完整的回呼與模型價回呼都不寫。

### Modified Capabilities

## Impact

- `OptionTopMktDataHandler.tickOptionComputation` 與既有的 `writeComputation`。key 前綴沿用現在的 `computationPrefixKey`。
- 不改 `com.ib/`。`EDecoder` 把未算出的欄位換成 `Double.MAX_VALUE` 這件事維持原樣，由 handler 拒絕整筆。
- 沒有下游讀者。`:Computation:Model` 停止刷新不是對既有消費者的破壞性變更。
- 不新增測試。`Redis` 一被載入就依環境變數建連線池。
