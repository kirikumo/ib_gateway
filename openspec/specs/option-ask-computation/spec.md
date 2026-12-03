# option-ask-computation Specification

## Purpose

把選擇權 top 行情裡、用賣價反推出來且八個數字都已算出的希臘值寫進 Redis，讓讀者拿到的每一筆都是完整內容。

## Requirements

### Requirement: 合格的賣價希臘值寫入 Ask
選擇權 top 行情收到賣價計算，且該筆是用賣價反推（`tickAttrib` 為 1）、`impliedVol`、`delta`、`optPrice`、`pvDividend`、`gamma`、`vega`、`theta`、`undPrice` 都不是 `Double.MAX_VALUE` 時，系統 SHALL 寫入 `URANUS:{exchange}:{pair}:{gw}:Computation:Ask`，TTL MUST 為 2764800 秒。JSON MUST 含這八個數值、`updateTime` 與 `live`，且 MUST NOT 含最後成交時間。`updateTime` MUST 是這次寫入的 Unix 毫秒。即時賣價的 `live` MUST 為 true，延遲賣價的 `live` MUST 為 false。

#### Scenario: 即時賣價且八個數字都齊
- **WHEN** 回呼是即時賣價計算，`tickAttrib` 為 1，八個數值都不是 `Double.MAX_VALUE`
- **THEN** `URANUS:{exchange}:{pair}:{gw}:Computation:Ask` 的 TTL 為 2764800 秒，JSON 含這八個數值、寫入當下的 `updateTime`，`live` 為 true，且沒有最後成交時間

#### Scenario: 延遲賣價且八個數字都齊
- **WHEN** 回呼是延遲賣價計算，`tickAttrib` 為 1，八個數值都不是 `Double.MAX_VALUE`
- **THEN** 同一把 Ask key 被寫入，`live` 為 false，其餘欄位與即時賣價相同

### Requirement: 條件不符時保留上一筆
賣價計算的 `tickAttrib` 不是 1，或八個數值有任一是 `Double.MAX_VALUE`，或回呼不是賣價計算時，系統 MUST NOT 寫入 Ask key。已存在的 Ask key MUST 維持上一筆完整內容。

#### Scenario: 用波動率推價格
- **WHEN** 回呼是賣價計算，但 `tickAttrib` 為 0，且八個數值都不是 `Double.MAX_VALUE`
- **THEN** Ask key 不被這筆回呼改寫

#### Scenario: 有欄位尚未算出
- **WHEN** 回呼是賣價計算，`tickAttrib` 為 1，且八個數值裡至少一個是 `Double.MAX_VALUE`
- **THEN** Ask key 不被這筆回呼改寫

#### Scenario: 買價、最後成交或模型價
- **WHEN** 回呼是買價、延遲買價、最後成交、延遲最後成交、模型價或延遲模型價計算
- **THEN** Ask key 不被這筆回呼改寫

### Requirement: 停止寫入 Model key
選擇權計算回呼 MUST NOT 再寫入 `URANUS:{exchange}:{pair}:{gw}:Computation:Model`。系統 MUST NOT 主動刪除已經存在的 Model key。

#### Scenario: 模型價回呼
- **WHEN** 回呼是模型價或延遲模型價計算
- **THEN** Model key 不被寫入，已存在的 Model key 也不被刪除

#### Scenario: 合格的賣價回呼
- **WHEN** 回呼符合寫入 Ask key 的條件
- **THEN** 只寫 Ask key，不寫 Model key
