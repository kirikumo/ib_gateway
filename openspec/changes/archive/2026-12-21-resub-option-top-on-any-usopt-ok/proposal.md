# Proposal

## Why

目前 `GatewayController` 只有在這個行程內先收到 `usopt` 的 `2103` 或 `2108`、把本地 `usoptDown` 設為 `true` 後，才會在隨後的 `usopt` `2104` 重訂選擇權 top。實務上只要程式在 `usopt` 已閒置時重啟（例如 `2026-12-15 14:18` 重啟後、`15:29` 訂閱叫醒 `usopt`），或經過每日重連（`09:15`、`1100`/`1102`）後 `usopt` 未再發出 `2108`，本地 `usoptDown` 會維持 `false`；22:45 訂閱的 12 張 SPX 選擇權即使叫醒 `usopt` 並收到 `2104`，仍不會重訂，盤口會一直停到凌晨 03:18–03:29 `hfarm` 斷線觸發全部重訂才恢復。

## What Changes

- 移除 `usoptDown` 前置條件：每次收到 `usopt`（不含 `usopt.nj` 或其他場站）的 `2104` 時，只要當時仍有「送出時間早於或等於這次 `2104`」的選擇權 top 訂閱，就直接取消並重訂這些選擇權 top，並將對應 `IBGateway:SubTop` 寫回 `"1"`。
- 若收到 `usopt` 的 `2104` 時沒有任何符合條件的選擇權 top，直接結束，不重訂也不輸出重訂日誌。
- `usopt` 的 `2104` 仍不取消、不重送外匯 top、股票 top 與 depth，也不影響 `BaseIBController` 對 `2104` 的連線正常標記。
- `317`、`2103`、`2105`、`2108` 的全部行情重訂，以及 `SubTop`／`SubDepth` 的旗標語意維持現狀。

## Capabilities

### New Capabilities

### Modified Capabilities
- `market-data-subscription`: 放寬 `usopt` 收到 `2104` 時重訂選擇權 top 的觸發條件，不再要求本行程先前必須收過 `usopt` 的 `2103` 或 `2108`；並明確規範無符合條件的選擇權訂閱時略過重訂。

## Impact

- 受影響程式：`src/main/java/com/avalok/ib/GatewayController.java`（移除 `usoptDown` 欄位與其更新邏輯，調整 `case 2104` 與 `resubscribeOptionTopOpenedBefore`）。
- 不改 `com.ib/`，不改 `OptionTopMktDataHandler`、`TopMktDataHandler`、`DeepMktDataHandler`，不改 `SubTop`／`SubDepth` 鍵值與下游協議。
- 規格同步：`openspec/specs/market-data-subscription/spec.md` 中「usopt 恢復時重訂恢復前的選擇權 top」與「其他 2104 不觸發這段重訂」兩項需求會更新。
- 不新增測試。
