# Design

## Context

見 proposal.md 的 Why。寫入點是 `OptionTopMktDataHandler.tickOptionComputation`。key 前綴已是 `computationPrefixKey`（`URANUS:{exchange}:{pair}:{gw}`）。`writeComputation` 已用 `Redis.setex(key, 2764800, json)`。`EDecoder` 把 IB 的未算出哨兵（`-1` / `-2`）換成 `Double.MAX_VALUE` 後才進 handler。這個檔案的行情分支用 `if` / `else if`，不用 `switch`（`TickType`）：javac 的 synthetic switch map 在 class 檔缺失時會打死 IB 進線執行緒。

## Goals / Non-Goals

**Goals:**

- 只有用賣價反推、且八個數值都齊的回呼才寫 `:Computation:Ask`。
- 不合格的回呼留下上一筆完整 JSON。
- 模型價不再寫入 Redis。

**Non-Goals:**

- 不改 `LAST_OPTION` / `DELAYED_LAST_OPTION` 對 `lastGamma`、`lastVega`、`lastTheta`、`lastDeltaDollars`、`isLive` 的記憶體更新。
- 不刪已存在的 `:Computation:Model`，不縮短 TTL，不加讀者。
- 不改 `com.ib/`，不新增測試。

## Decisions

1. **先判斷再組 JSON。** 條件是 `ASK_OPTION` 或 `DELAYED_ASK_OPTION`，且 `tickAttrib == 1`，且八個 double 與 `Double.MAX_VALUE` 的 `Double.compare` 都不為 0。通過才組物件並呼叫既有 `writeComputation`。不合格直接返回該分支，不呼叫 `setex`。部分欄位合併會讓讀者看到半包，這組 key 又還沒有讀者，所以整筆跳過。
2. **同一把 key 給即時與延遲。** 同一時間只有一種行情型態。`live` 由 tick 種類決定，不另開 Delayed key。行情型態切換時後到的合格回呼覆蓋前一筆，讀者用 `live` 與 `updateTime` 分辨。
3. **`tickAttrib` 只接受 1。** 這版 API 從 server 156 起就有這個欄位，目前連線遠高於該版本。`0` 是用波動率推價格，寫進同一把 key 會蓋掉賣價反推的那筆。不把缺欄位時的 `Integer.MAX_VALUE` 當成合格。
4. **JSON 不含 `lastTickTime`。** 該欄位是選擇權最後成交時間，初始值為 0，和賣價計算不是同一件事。`updateTime` 用寫入當下的 `System.currentTimeMillis()`。
5. **沿用 `if` / `else if`，不改成 `switch (TickType)`。** 理由見 Context。
6. **`writeComputation` 的註解掉的 Redis 日誌維持不印。** 賣價計算會跟著標的價格頻繁回來，打開會再製造逐筆日誌。

## Risks / Trade-offs

- [訂閱停掉後 Ask key 最多再留 32 天] → 讀者必須用 `updateTime` 判斷舊不舊。這次不改 TTL。
- [賣價很寬時，算出來的隱含波動率可以很大，但不是 `Double.MAX_VALUE`] → 照寫。那是賣價上的希臘值，不是未算出的哨兵。
- [即時與延遲在切換當下都可能各來一筆] → 後寫入的覆蓋前一筆，`live` 標出種類。不併存兩把 key。
- [Model key 停寫後，舊值留到 TTL] → 沒有讀者。不主動 `DEL`，避免誤刪別的程序剛寫過的同名鍵。

## Migration Plan

部署新程式後，合格的賣價回呼開始寫 `:Computation:Ask`，`:Computation:Model` 不再刷新。回滾是還原 handler。舊 Model key 繼續等到原本的 TTL，不另做清理。

## Open Questions

無。
