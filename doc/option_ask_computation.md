# 選擇權賣價希臘值

下游用 `GET` 讀一把 Redis 字串。沒有推播頻道。內容是賣價計算（即時或延遲）、且八個數字都已算出的那一筆。買價、最後成交、模型價都不在這把鍵裡。

## 前提

該選擇權已經用 `SUB_TOP_MARK` 訂了 top。只有 `OPT` 與 `FOP` 會寫這把鍵。IB 要同時有這張選擇權和標的的行情，才算得出希臘值。缺賣價、或還有欄位沒算出來時，這把鍵不會被空值蓋掉。

閘道訂閱 top 時指定延遲行情。有即時權限時，IB 仍可能送來即時計算。以 JSON 的 `live` 為準，不要假設數字是當下的賣價。

## 鍵

```
URANUS:{exchange}:{pair}:{gw}:Computation:Ask
```

`{gw}` 是 `TWS_GATEWAY_NAME`。`{exchange}` 與 `{pair}` 跟同一張合約的 top 盤口頻道相同。盤口頻道是：

```
URANUS:{exchange}:{pair}:{gw}:full_odbk_channel
```

把結尾的 `full_odbk_channel` 換成 `Computation:Ask` 就是這把鍵。`pair` 不要自己重排小數；選擇權的形狀是 `{currency}-{symbol}@{expiry}@{multiplier}{C|P}{strike}@{conid}`，`strike` 沿用合約上的數字字串。

Redis 型別是 STRING。TTL 2764800 秒（32 天）。每次合格寫入都整包覆寫，並重設 TTL。

```
GET URANUS:SMART:USD-AAPL@20261218@100C150.0@265598:paper1:Computation:Ask
```

## JSON

數字是 JSON number，不是字串。`live` 是 boolean。沒有最後成交時間。

```json
{
  "impliedVol": 0.2512,
  "delta": 0.42,
  "optPrice": 3.15,
  "pvDividend": 0.0,
  "gamma": 0.018,
  "vega": 0.12,
  "theta": -0.04,
  "undPrice": 189.5,
  "updateTime": 1760000000456,
  "live": false
}
```

| 欄位 | 含義 |
|---|---|
| `impliedVol` | 賣價計算回報的隱含波動率。股票選擇權多半是小數（`0.25` 表示 25%）。部分期貨選擇權是價格波動率，單位不是百分比。閘道不換算 |
| `delta` | 對應這個賣價的 delta |
| `gamma` | 對應這個賣價的 gamma |
| `vega` | 對應這個賣價的 vega |
| `theta` | 對應這個賣價的 theta |
| `optPrice` | 這次計算用的選擇權價格，即當時的賣價 |
| `pvDividend` | 標的預期股利的現值 |
| `undPrice` | 計算當下的標的價格 |
| `updateTime` | 閘道寫入這把鍵的 Unix 毫秒。用來判斷舊不舊 |
| `live` | `true`：這筆是即時賣價計算。`false`：這筆是延遲賣價計算 |

八個希臘值欄位與 TWS 同一套單位，閘道不縮放、不改符號。

## 怎麼判斷能不能用

| 看到的 | 意義 |
|---|---|
| 鍵不存在 | 還沒寫過一筆八個數字都齊的賣價計算。可能沒訂閱、沒有賣價，或標的沒有行情 |
| 鍵在，`updateTime` 很舊 | 之後的計算不完整，或訂閱已經停了。鍵最多再留 32 天。鍵還在不等於還在報價 |
| `live` 為 `false` | 用的是延遲賣價。延遲多久以 IB 這筆行情為準 |
| 波動率大得不像百分比，但不是缺值 | 照寫。那是賣價上算出來的數，不是「還沒算出」 |

不合格的回呼不寫、也不刪鍵。上一筆完整 JSON 留到下一筆合格寫入，或 TTL 到期。不合格包括：任一數字尚未算出、買價、最後成交、模型價。閘道不依 `tickAttrib` 過濾賣價計算。

## 不要讀的鍵

`URANUS:{exchange}:{pair}:{gw}:Computation:Model` 已停止寫入。舊值可能留到原本的 TTL，內容不是賣價希臘值。不要讀。
