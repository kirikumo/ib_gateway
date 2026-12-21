# Tasks

## 1. GatewayController 移除 usoptDown 門檻

- [x] 1.1 在 `src/main/java/com/avalok/ib/GatewayController.java` 移除 `usoptDown` 欄位與 `case 2103`／`case 2108` 的 `usoptDown` 設值，並將 `isUsoptFarm` 簡化為 `isUsoptOk(String errorMsg)`（僅精確比對 `OK:` 後的 `"usopt"`，排除 `usopt.nj`）；驗證 `case 2103`／`case 2108` 仍呼叫 `restartMarketData()` 且不影響其他場站。
- [x] 1.2 調整 `GatewayController.message` 的 `case 2104` 與 `resubscribeOptionTopOpenedBefore(long eventTimeMs)`：收到 `usopt` 的 `2104` 先執行 `super.message(...)`，再收集 `_optionTopTasks` 中 `subscribedAtMs() <= eventTimeMs` 的項目，若為空直接返回不印日誌，若非空才印出 info 並逐筆取消、重訂及寫回 `IBGateway:SubTop` `"1"`；驗證外匯 top、股票 top 與 depth 未被觸及。

## 2. 編譯與既有測試驗證

- [x] 2.1 以 Java 17 以上環境執行 `mvn test`（維持 `pom.xml` Java 14 source/target 且不新增測試、不修改 `src/main/java/com/ib/`），確認編譯與既有測試全部通過。
- [x] 2.2 檢查 `git diff`，確認只變更 `GatewayController.java`（與相關 OpenSpec 文件）且縮排與括號風格符合原檔。
