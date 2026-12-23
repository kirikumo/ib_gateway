# Tasks

## 1. 查詢快取與併發去重協調器

- [x] 1.1 新增 `com.avalok.ib.handler.RedisQueryCoordinator`，實作 10 分鐘記憶體快取（含過期剔除與容量上限）、同條件 in-flight 併發去重（合併多筆 `reqId`）、只快取非空正常結果、單筆寫入失敗隔離與 `clearCache()`，並提供 package-private 時鐘與寫入器注入點供無 Redis 測試；撰寫 JUnit 4 單元測試 `RedisQueryCoordinatorTest` 覆蓋快取命中／逾時、併發合併、空結果／錯誤不快取與單筆寫入異常不影響其他等待者，並以 Java 17+ 執行 `mvn test -Dtest=RedisQueryCoordinatorTest` 驗證通過。

## 2. 執行緒安全的 IB 查詢派發與錯誤／斷線收尾

- [x] 2.1 在 `ResilientApiController` 新增執行緒安全的 `secDefOptParamsPending` 與 `contractDetailsPending`（`ConcurrentHashMap` + `AtomicBoolean` 防重複收尾），覆寫 `securityDefinitionOptionalParameter`、`securityDefinitionOptionalParameterEnd`、`contractDetails`、`bondContractDetails`、`contractDetailsEnd` 與 `error`，並提供 `failAllPendingQueries()` 批次失敗收尾與 `isClientConnected()` 檢查；不修改 `src/main/java/com/ib/`。
- [x] 2.2 在 `IBApiController` 新增 `reqSecDefOptParams(...)`、`isClientConnected()` 與 `failAllPendingQueries()`，並將 `reqContractDetailsToRedis(...)` 改經由 `ResilientApiController` 的追蹤機制發送（與 `ApiController.m_reqId` 同步遞增，不撞號、不洩漏 map）；撰寫 JUnit 4 單元測試 `ResilientApiControllerQueryTest` 驗證 `secDefOptParams` 與 `contractDetails` 的正常結束、TWS `error(reqId)` 立即收尾、`failAllPendingQueries()` 補寫空結果且不重複觸發，並以 Java 17+ 執行 `mvn test -Dtest=ResilientApiControllerQueryTest` 驗證通過。

## 3. `FIND_SEC_DEF_OPT_PARAMS` 指令與參數輸出

- [x] 3.1 新增 `com.avalok.ib.handler.SecDefOptParamsHandler`，負責將 IB 回傳的多筆 `(exchange, underlyingConId, tradingClass, multiplier, expirations, strikes)` 組成 JSON 陣列（`expirations` 升冪排序、`strikes` 數值升冪排序、`multiplier` 經 `IBContract.normalizeMultiplier` 去尾零）與規範化查詢鍵／請求參數校驗（`underlyingSymbol` 非空、`underlyingSecType` 僅限 `STK`/`IND`/`FUT`、`underlyingConId > 0`、`futFopExchange` 預設 `""`）；撰寫 JUnit 4 單元測試 `SecDefOptParamsHandlerTest` 驗證排序、多 `tradingClass` 保留、乘數正規化與參數校驗，並執行 `mvn test -Dtest=SecDefOptParamsHandlerTest` 驗證通過。
- [x] 3.2 在 `GatewayController` 接上 `FIND_SEC_DEF_OPT_PARAMS` 指令，串接參數校驗、未連線檢查（立刻寫 `"[]"` 至 `IBGateway:ReqIdSecDefOptParams:{id}` 並於 ACK 回 `ibApiId: 0` 與 `err`）、`RedisQueryCoordinator` 快取／去重（TTL 10 分鐘，結果寫入 TTL 300 秒）以及 `_postDisconnected()`／shutdown hook 收尾與 `RESET` 清快取；確認編譯通過（`mvn test-compile`）。

## 4. `FIND_CONTRACTS_TO_REDIS` 快取、去重與斷線／錯誤收尾

- [x] 4.1 為 `FIND_CONTRACTS_TO_REDIS` 實作正規化合約查詢鍵（涵蓋 `IBContract` 各比對欄位且正規化乘數）並接入 `RedisQueryCoordinator`（TTL 10 分鐘，僅快取正常完成的非空結果；命中時寫入 `IBGateway:ReqIdContract:{id}` 並回 ACK `ibApiId: 0`；未命中完成時照既有流程同步更新 `ContractDetailsHandler.contractDetails(list)`）。
- [x] 4.2 在 `GatewayController.queryContractListToRedis` 補齊 `contract` 缺失與未連線檢查（立刻寫 `"[]"` 至 `IBGateway:ReqIdContract:{id}` 並於 ACK 回 `ibApiId: 0` 與 `err`，不再誤回舊 `lastReqId()`），並確保 `_postDisconnected()` 與 shutdown hook 透過 `failAllPendingQueries()` 補寫在途請求 `"[]"`、`RESET` 清空快取；撰寫 JUnit 4 單元測試涵蓋查詢鍵正規化（含 `"100"` 與 `"100.0"` 等價）、快取與去重、無效參數／未連線立即寫 `"[]"`，並執行對應 `mvn test` 驗證通過。
- [x] 4.3 更新 `doc/ibkr_place_order_SOP.md`，補充 `FIND_SEC_DEF_OPT_PARAMS` 指令格式、回傳 key（`IBGateway:ReqIdSecDefOptParams:{id}`）與兩段式 `OPT`/`FOP` 查詢說明，以及 `FIND_CONTRACTS_TO_REDIS` 快取與失敗收尾行為，並檢查文件範例 JSON 與欄位名稱與規格一致。

## 5. 整合驗證

- [x] 5.1 使用 Java 17+ 執行完整 `mvn test`，確認所有既有與新增 JUnit 4 測試全數通過且未觸發 `com.bitex.util.Redis` 初始化，並以 `git diff src/main/java/com/ib/` 確認未修改任何 IB 官方程式碼。
