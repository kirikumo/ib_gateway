# Tasks

## 1. 風控 pair 日期解析與快取明細套用修正

- [x] 1.1 在 `RmPair.java` 新增 `contractYmd(Contract)`（優先取 8 碼 `lastTradeDate`，缺失時擷取 `lastTradeDateOrContractMonth` 首段並嚴格驗證 8 碼 `yyyyMMdd`，排除 6 碼合約月）並用於 `pair(Contract)` 的 `FUT`／`OPT`／`FOP` 分支
- [x] 1.2 更新 `RmOrderFeed.java`：在 `onLive()` 套用 `detailByConId` 中已快取的同 `conId` 合約明細，並在 `applyDetails()` 以 `RmPair.contractYmd` 同步保留有效 8 碼日期；同時更新 `doc/ibkr_risk_feed.md` 補充 8 碼 `lastTradeDateOrContractMonth` 來源說明

## 2. 驗證與變更檢查

- [x] 2.1 以 Java 17 執行 `mvn test` 確認既有全部 JUnit 4 測試通過，並檢查 `git diff` 與 `openspec validate` 確認未改動 `src/main/java/com/ib/` 且符合檔案既有縮排與註解規範
