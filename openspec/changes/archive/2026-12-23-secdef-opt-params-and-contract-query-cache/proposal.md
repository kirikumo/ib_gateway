# Proposal

## Why

下游前端搜尋 `OPT`／`FOP` 合約時，若在未知到期日的情況下直接以 `FIND_CONTRACTS_TO_REDIS` 發送未指定 `lastTradeDateOrContractMonth` 的期權查詢，會觸發 IBKR / TWS 對 wildcard derivative `reqContractDetails` 的靜默 60 秒節流（整個 session 跨標的共用，每 60 秒才放行 1 筆），導致第 2 次起的查詢耗時 26～58 秒並超過下游 30 秒逾時。此外，`FIND_CONTRACTS_TO_REDIS` 目前沒有查詢快取或同條件併發去重，且在 Gateway 未連線、查詢中途斷線或關機重啟時不會對 `IBGateway:ReqIdContract:{id}` 補寫空陣列，使呼叫端乾等滿 30 秒逾時。下游已確認切換為兩段式期權查詢流程，需要 Gateway 開放 `reqSecDefOptParams` 指令並補齊上述防護。

## What Changes

- 新增 `FIND_SEC_DEF_OPT_PARAMS` Redis 指令（走 `IBGateway:{gateway}:CMD`，結果寫入 `IBGateway:ReqIdSecDefOptParams:{id}`，TTL 300 秒），封裝 IBKR `reqSecDefOptParams` 支援 `STK`／`IND`／`FUT` 底層標的（覆蓋美股 `OPT`、港股 `OPT`、指數 `OPT`、期貨 `FOP`），輸出已排序的 `expirations`（`YYYYMMDD`）與 `strikes`、去尾零正規化後的 `multiplier`，並完整保留所有 `(exchange, tradingClass, multiplier)` 組合。
- 為 `FIND_SEC_DEF_OPT_PARAMS` 與 `FIND_CONTRACTS_TO_REDIS` 補齊一致的失敗與斷線收尾：
  - 參數缺漏／不合法或送出當下 Gateway 未連線時，於 `IBGateway:{gateway}:ACK` 回覆 `ibApiId: 0` 與 `err`，同時立即寫入 `"[]"` 至對應的 `IBGateway:ReqId*:{id}`（TTL 300 秒）。
  - TWS 回報該 `reqId` 錯誤時，立即結束請求並寫入 `"[]"`。
  - 查詢在途時若 Gateway 斷線（`_postDisconnected`）或正常關機（shutdown hook），將所有在途請求立即補寫 `"[]"`。
- 為 `FIND_CONTRACTS_TO_REDIS` 與 `FIND_SEC_DEF_OPT_PARAMS` 加上記憶體查詢快取（TTL 10 分鐘，僅快取正常完成的非空結果）與同條件併發去重（in-flight dedup）；命中快取時直接寫入該次請求的 `IBGateway:ReqId*:{id}` 並回覆 ACK `ibApiId: 0`。
- 在 `com.avalok.ib.controller` 層自行以執行緒安全結構追蹤 `reqSecDefOptParams` 與 `reqContractDetailsToRedis` 的在途請求與錯誤派發，避開 vendored `ApiController` 的非執行緒安全 `HashMap`、callback map 洩漏及 `error()` 未通知 `reqSecDefOptParams` 的缺陷，不修改 `src/main/java/com/ib/`。
- 同步更新文件 `doc/ibkr_place_order_SOP.md` 記錄 `FIND_SEC_DEF_OPT_PARAMS` 與 `FIND_CONTRACTS_TO_REDIS` 行為。

## Capabilities

### New Capabilities
- `secdef-opt-params`: 定義 `FIND_SEC_DEF_OPT_PARAMS` 指令的請求參數校驗、IB `reqSecDefOptParams` 查詢與錯誤／斷線收尾、`IBGateway:ReqIdSecDefOptParams:{id}` 排序與乘數正規化輸出，以及查詢快取與同條件併發去重。

### Modified Capabilities
- `contract-details-query`: 新增 `FIND_CONTRACTS_TO_REDIS` 的記憶體查詢快取（TTL 10 分鐘，僅快取非空成功結果）、同條件併發去重，以及未連線／無效參數／斷線或關機時對 `IBGateway:ReqIdContract:{id}` 立即補寫 `"[]"` 的規範。

## Impact

- 受影響程式碼與文件：
  - `src/main/java/com/avalok/ib/controller/ResilientApiController.java`（覆寫 `securityDefinitionOptionalParameter`、`securityDefinitionOptionalParameterEnd`、`contractDetails`、`bondContractDetails`、`contractDetailsEnd`、`error`，以執行緒安全方式管理在途請求與斷線清理）
  - `src/main/java/com/avalok/ib/controller/IBApiController.java`（新增 `reqSecDefOptParams` 封裝、調整 `reqContractDetailsToRedis` 走追蹤機制並提供斷線／關機批次失敗收尾）
  - `src/main/java/com/avalok/ib/handler/SecDefOptParamsHandler.java`（新類別：組裝排序後的 JSON、正規化 `multiplier`、寫入 `IBGateway:ReqIdSecDefOptParams:{id}`）
  - `src/main/java/com/avalok/ib/handler/QueryResultCache.java` 或對應快取／去重元件（管理 `FIND_CONTRACTS_TO_REDIS` 與 `FIND_SEC_DEF_OPT_PARAMS` 的 10 分鐘快取與 in-flight dedup）
  - `src/main/java/com/avalok/ib/GatewayController.java`（新增 `FIND_SEC_DEF_OPT_PARAMS` 指令、接入快取與去重、在 `_postDisconnected()` 與 shutdown hook 補寫在途請求 `"[]"`）
  - `doc/ibkr_place_order_SOP.md`（補充 `FIND_SEC_DEF_OPT_PARAMS` 介面與 `FIND_CONTRACTS_TO_REDIS` 行為說明）
  - 對應 JUnit 4 單元測試（不載入 `com.bitex.util.Redis`）
- 不修改 `src/main/java/com/ib/` 官方程式碼。
- 向後相容：`FIND_CONTRACTS_TO_REDIS` 既有成功輸出結構維持不變，快取命中與失敗補寫皆維持 JSON Array 格式。
