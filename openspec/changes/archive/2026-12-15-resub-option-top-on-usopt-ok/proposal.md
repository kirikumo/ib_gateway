# Proposal

## Why

2026-12-14 22:45，12 張 SPXW 選擇權 top 在 `usopt` 仍閒置時送出。約兩秒後 `usopt` 以 2104 恢復，閘道沒有重訂，這批 ticker 只留下一張空快照，`IBGateway:SubTop` 卻維持 `"1"`。下游看到 `"1"` 就不再送 `SUB_TOP_MARK`。盤口停到 03:18，才被另一個場站的 2103 連帶全部重訂而恢復。

## What Changes

- `usopt` 先出現 2103 或 2108、之後第一次 2104 時，只重訂「送出時間早於或等於這次 2104」且仍在訂的選擇權 top。只記中斷與否，不記中斷開始時間。重訂沿用現在的取消再訂閱，`SubTop` 再寫成 `"1"`，然後清掉中斷。
- 這次 2104 不取消、不重送外匯 top、股票 top 與 depth。depth 仍只在現有的 317、2103、2105、2108 全部重訂裡。同時有效的 depth 上限是 3，309 會拿掉訂閱却不改 `SubDepth`。
- `usopt.nj`、其他場站的 2104、以及這個行程裡 `usopt` 尚未 2103／2108 就來的 2104，不走這段。2104 之後才送出的選擇權 top 也不在這次裡。
- 317、2103、2105、2108 的全部行情重訂維持現狀。
- `SubTop` 與 `SubDepth` 的 `"1"`／`"2"`／刪除維持現狀。不因報價安靜而改旗標或重訂。

## Capabilities

### New Capabilities

- `market-data-subscription`: top 與 depth 的訂閱旗標，以及 `usopt` 從斷線或閒置恢復時，重訂恢復前已送出的選擇權 top。

### Modified Capabilities

## Impact

- `GatewayController` 對 2104 的處理，以及選擇權 top 送出時間的記錄。2104 仍須維持現在的連線正常標記。
- 不改 `com.ib/`，不改 `SubTop`／`SubDepth` 的鍵與取值，不改 depth 的 309 處理，不改 snapshot 加 stream 的雙重請求。
- 下游仍只看 `"1"` 決定要不要再送訂閱。這次不改下游。
- `usopt` 恢復時，不取消當時仍在訂的外匯 top、股票 top 與 depth。
- 不新增測試。
