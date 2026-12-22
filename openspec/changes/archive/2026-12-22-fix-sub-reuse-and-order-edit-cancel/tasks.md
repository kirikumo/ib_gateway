# Tasks

## 1. 行情訂閱複用與權限錯誤隔離

- [x] 1.1 在 `GatewayController.java` 的 `subscribeTopDataAndMarkHost` 與 `subscribeDepthDataAndMarkHost` 加入既有活躍訂閱複用判斷（當活躍任務存在且 `SubData.state == SubState.SUCCESS` 時僅登記 `hostName`、維持旗標 `"1"` 並回傳既有 `apiId`，不取消重訂），並透過 `mvn test-compile` 確認無編譯錯誤
- [x] 1.2 修正 `GatewayController.java` 的 `handleSubscribeError(int id)`，僅對 `subData.apiId == id` 的 top 或 depth 通道寫入 `"2"`、將 `SubData` 標為 `SubState.ERROR` 並移除對應 `hostName`，檢查程式邏輯確認失敗後重新訂閱會走新建路徑且不誤傷另一通道

## 2. EDIT_ORDER 解碼零值淨化

- [x] 2.1 在 `IBOrder.java` 新增 `sanitizeForModify()`（非 `VOL` 訂單將 `volatilityType` 與 `referencePriceType` 重設為 `Integer.MAX_VALUE`，所有訂單將 `duration == 0` 重設為 `Integer.MAX_VALUE`），並在 `GatewayController.editOrder` 呼叫 `placeOrder(ibOrder)` 前執行，透過 `mvn test-compile` 確認無編譯錯誤且不修改 `src/main/java/com/ib/`

## 3. 待確認委託撤單支援與空值防護

- [x] 3.1 在 `AllOrderHandler.java` 新增獨立的 `_pendingSubmittedByOMSId` 映射及 `registerSubmittedOrder`、`pendingOrderByOMSId`，並於 `writeToCacheAndOMS` 與 `resetStatus` 清理對應條目，確認不影響 `initOMS()` 與 `orderByOMSId()`
- [x] 3.2 更新 `GatewayController.placeOrder`（新單取得非零 `orderId` 後登記待確認表）與 `GatewayController.cancelOrder`（正式快取查無時改查待確認表，並以 `null` cancel handler 送出 `cancelOrder(orderId)` 避免重複回調），並在 `IBOrder.toOMSJSON()` 防護 `orderState == null` 與無效 `filledQuantity`

## 4. 整體驗證

- [x] 4.1 以 Java 17 執行 `mvn test` 確認既有全部 JUnit 4 測試通過，並檢查 `git diff` 確認未改動 `src/main/java/com/ib/` 且符合檔案既有縮排與註解規範
