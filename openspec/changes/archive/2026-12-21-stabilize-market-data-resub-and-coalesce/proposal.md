# Proposal

## Why

對照 `ib_gateway.2026-12-19.log` 美股時段實測與下游 Redis 行情統計，目前行情重訂與推播仍有 4 項影響交易系統穩定性的根因：(1) 歷史資料場站斷線（`code:2105` HMDS）仍觸發即時行情全體重訂；(2) `subscribeTopData` 同毫秒對同一合約連送 `snapshot=true` 與 `snapshot=false`，加上每檔重複送 `reqMktDataType` 與無 pacing 爆量送單，導致 TWS 延遲行情（`code:10167`）偶發只綁到一次性 snapshot、真正 streaming 訂閱永久僵死且 `SubTop` 仍為 `"1"`；(3) `2103`／`2108` 仍立即全體重訂，與新版 `2104` 疊加成雙重重訂，且非美股指場站（如 `hfarm`、`jfarm`、`afarm`）的 `2104` 仍會誤重訂美股選擇權；(4) 每次 `BID_SIZE`/`ASK_SIZE` 立即同步廣播導致大量單邊空盤口與同毫秒半套假倒掛（`bid > ask`），且 `nowMarketDataType` 未賦值會將已算好的 `delayMs` 洗回 `null`。

## What Changes

- **收斂斷線／重置重訂觸發，移除無關與雙重重訂**：
  - `code:2105`（HMDS 歷史資料場站斷線）、`code:2103`（場站斷線當下）與 `code:2108`（場站閒置）不再觸發即時行情全體重訂，統一交由場站恢復事件 `code:2104` 依資產與區域分區執行單次合併重訂。
  - `code:317`（Market depth RESET）改為僅重訂 `_depthTasks`，不打擾 top 與選擇權 top；TWS 連線重建（`_postConnected`）維持全部重訂。
- **細化 `2104` 美區與非美區選擇權分區**：
  - 利用訂閱前已取得的合約詳情（`validExchanges`、`exchange` 與次要 `timeZoneId`）將選擇權歸類為美區（`US`，包含無 `primaryExch` 的 `SMART` 美股選擇權如 SPXW）、非美區（`NON_US`）或未知（`UNKNOWN` 安全退路）。
  - `usopt`／`usopt.nj` 僅重訂美區（或未知）選擇權；`usfarm`／`usfarm.nj` 僅重訂非外匯／非期貨的 top（絕不觸及任何選擇權）；非美股指場站（`hfarm`、`jfarm`、`afarm`、`cafarm`、`eufarm`）重訂非外匯／非期貨的 top 與非美區（或未知）選擇權；`cashfarm`、`usfuture` 與未知場站退路維持不變。
- **消除 snapshot/stream 競態與批次爆量**：
  - `subscribeTopData` 移除多餘的 `snapshot=true` 請求，top 與選擇權 top 皆改送單一 `snapshot=false` streaming 請求。
  - `reqMktDataType(MarketDataType.DELAYED)` 改為連線／`1102` 重連／各批次重訂開始前統一送 1 次，不再於迴圈內對每檔重複發送。
  - 批次重訂（`2104`、`317`、`_postConnected`）加入約 `30ms` 的 per-contract pacing，且逐筆進出 `mktDataSubLock`，每檔出列時再確認仍連線、handler 未被替換且 shareHost 非空，確保排隊期間收到退訂不會復活合約。
- **Leading-edge 微聚合推播與 `delayMs` 狀態修正**：
  - `TopMktDataHandler` 與 `OptionTopMktDataHandler` 的 `full_odbk_channel` 推播改為 leading-edge 固定上限微聚合（5ms 視窗，雙邊 bid/ask 成對更新即提早 flush），並加入 per-handler 鎖與關閉旗標（退訂／替換後取消待發任務）。
  - 修正兩者 `marketDataType(int)` 未寫入 `nowMarketDataType` 的既有缺陷，確保重複 `marketDataType(3)` 不將已計算的 `delayMs` 洗回 `null`，且微聚合輸出維持最新時間戳與有效 `delayMs`。

## Capabilities

### New Capabilities

（無新增 capability）

### Modified Capabilities

- `market-data-subscription`: 移除 `2105`／`2103`／`2108` 的全體重訂、將 `317` 收斂為僅重訂 depth；細化 `2104` 美區與非美區選擇權分區；規範 top／選擇權 top 改為單一 streaming 訂閱、批次重訂 pacing 與 `reqMktDataType` 單次送出；以及規範 `full_odbk_channel` 的 leading-edge 微聚合與 `delayMs` 單調保留行為。

## Impact

- Affected code:
  - `src/main/java/com/avalok/ib/GatewayController.java`
  - `src/main/java/com/avalok/ib/handler/TopMktDataHandler.java`
  - `src/main/java/com/avalok/ib/handler/OptionTopMktDataHandler.java`
- Affected specs:
  - `openspec/specs/market-data-subscription/spec.md`
- External behavior / Redis & TWS impact:
  - `full_odbk_channel` 不再出現 11 秒空 snapshot 廣播，並大幅消除單邊空盤口與同毫秒假倒掛；單邊更新最大增加約 5ms 聚合延遲，雙邊成對更新維持亞毫秒立即推播。
  - 批次重訂 API 訊息量減少超過 50% 並平滑節流，消除延遲行情下個別選擇權僵死問題。
