# Design

## Context

見 [proposal.md](proposal.md) 的背景與動機。

目前實作現況：
- [OptionTopMktDataHandler.java](../../../src/main/java/com/avalok/ib/handler/OptionTopMktDataHandler.java) 定義了 `OptionRegion { US, NON_US, UNKNOWN }`，但 [TopMktDataHandler.java](../../../src/main/java/com/avalok/ib/handler/TopMktDataHandler.java) 尚無區域欄位。
- [GatewayController.java](../../../src/main/java/com/avalok/ib/GatewayController.java) 在 `usfarm`、`hfarm`、`jfarm`、`afarm`、`cafarm`、`eufarm` 收到 `2104` 時，會重訂所有非 `CASH`／非 `FUT` 的 `_topTasks`（跨國股票互相重訂），且非美場站之間也會互相重訂彼此的 `NON_US` 選擇權；同時非美期貨（如 `HKFE`、`EUREX`、`OSE.JPN`、`SNFE`、`CDE`）未被納入所屬區域場站的 `2104` 重訂範圍。
- [ContractDetailsHandler.java](../../../src/main/java/com/avalok/ib/handler/ContractDetailsHandler.java) 快取的 `contractDetail` JSON 已包含 `contract`（含 `primaryExch`）、`validExchanges` 與 `timeZoneId`，在 `subscribeTopDataAndMarkHost` 訂閱前即已取得。

程式約束：維持 Java 14 語法（不使用 `record`），不修改 `src/main/java/com/ib/`，不寫死帳戶基礎幣別或依幣別猜區域，測試不得載入 `com.bitex.util.Redis`。

## Goals / Non-Goals

**Goals:**
- 以統一的市場區域列舉（`MarketRegion`）同時標記 `TopMktDataHandler` 與 `OptionTopMktDataHandler`。
- 讓 11 個已知 IB 行情場站（及 `.nj`／`nj` 鏡像場站）各自僅重訂所屬區域與資產類型的訂閱，消除跨區股票、選擇權與期貨互擾。
- 補齊非美區域期貨（`FUT`）與期貨選擇權（`FOP`）在所屬區域場站（`hfarm`、`eufarm`、`jfarm`、`afarm`、`cafarm`）的 `2104` 恢復。
- 維持嚴格零漏救保證：無法明確判定的合約歸為 `UNKNOWN`，未知場站歸為全體重訂。

**Non-Goals:**
- 不改變 `depth` 排除於 `2104` 之外、`1500ms` 滑動合併、`30ms` pacing、`5ms` leading-edge 微聚合與 `delayMs` 保護等既有行為。
- 不新增額外的外部設定檔或獨立類別檔（列舉可直接定義於 `TopMktDataHandler.MarketRegion` 供同套件與 `GatewayController` 共用，移除舊的 `OptionTopMktDataHandler.OptionRegion`）。

## Decisions

### Decision 1: 統一 `TopMktDataHandler.MarketRegion` 與相容建構子

- 於 `TopMktDataHandler` 定義 `public enum MarketRegion { US, CA, HK_APAC, JP, AU, EU, UNKNOWN }`。
- `TopMktDataHandler` 新增 `private final MarketRegion marketRegion;` 與 `marketRegion()` getter；保留既有 5 參數建構子（預設 `MarketRegion.UNKNOWN`，不影響既有單元測試），並新增接收 `MarketRegion` 的 6 參數建構子。
- `OptionTopMktDataHandler` 將 `OptionRegion` 替換為 `TopMktDataHandler.MarketRegion`（`marketRegion()` getter），保留既有 4 參數建構子（預設 `MarketRegion.UNKNOWN`）與接收 `MarketRegion` 的 5 參數建構子。
- `resubscribeOneTop` 與 `resubscribeOneOptionTop` 重訂時直接傳遞舊 handler 的 `h.marketRegion()`，避免重查快取或遺失區域資訊。

### Decision 2: 5 層優先序區域判定（`classifyMarketRegion`）

於 `GatewayController` 實作 package-private static `classifyMarketRegion(IBContract contract, JSONObject contractDetail)`，完全不讀取 `currency`：

1. **合約直接指定的非 `SMART` 交易所（`contract.exchange()`）**：
   - 若非空且不為 `"SMART"`（亦非 `"IDEALPRO"`／`"FXCONV"`），直接查交易所區域表（命中即回傳對應 `MarketRegion`）。
2. **主上市交易所（`primaryExch`）**：
   - 先讀 `contract.primaryExch()`，若為空再讀 `contractDetail.getJSONObject("contract")` 的 `"primaryExch"`。
   - 若命中交易所區域表即回傳（例如 `SMART:USD-AAPL` → `NASDAQ` → `US`；`SMART:CAD-KNT` → `TSE` → `CA`；`SMART:AUD-RMS` → `ASX` → `AU`）。
3. **可用交易所清單（`contractDetail.getString("validExchanges")`）**：
   - 逐一檢查逗號切分後的非 `"SMART"` token：
     - 若所有命中的 token 皆屬於**同一個** `MarketRegion`（例如無 `primaryExch` 的 `SMART` SPXW 含 `CBOE` → 唯一命中 `US`），回傳該區域。
     - 若同時命中**兩個以上不同**區域（跨區雙重掛牌歧義），不在此層猜測，繼續進入第 4 層。
4. **合約時區（`contractDetail.getString("timeZoneId")`）**：
   - `ASIA/TOKYO`、`JAPAN` → `JP`
   - `AUSTRALIA/*` → `AU`
   - 明確東亞／東南亞／南亞時區（`ASIA/HONG_KONG`、`ASIA/SHANGHAI`、`ASIA/CHONGQING`、`ASIA/SINGAPORE`、`ASIA/TAIPEI`、`ASIA/SEOUL`、`ASIA/KOLKATA`、`ASIA/CALCUTTA`、`ASIA/BANGKOK`、`ASIA/JAKARTA`、`ASIA/KUALA_LUMPUR`、`ASIA/MANILA`、`ASIA/HO_CHI_MINH`）→ `HK_APAC`（故意不把全部 `ASIA/*` 一概歸入 `hfarm`，例如中東 `Asia/Jerusalem` 在 IB 走 `eufarm`，留給 `UNKNOWN` 可確保兩邊都不漏救）
   - `EUROPE/*`、`MET`、`CET`、`GMT`、`BST`、`WET`、`EET` → `EU`
   - `AMERICA/TORONTO`、`AMERICA/VANCOUVER`、`AMERICA/MONTREAL`、`AMERICA/EDMONTON`、`AMERICA/WINNIPEG`、`AMERICA/HALIFAX`、`CANADA/*` → `CA`
   - `US/*`、`AMERICA/NEW_YORK`、`AMERICA/CHICAGO`、`AMERICA/DENVER`、`AMERICA/LOS_ANGELES`、`AMERICA/PHOENIX` → `US`（加拿大合約在第 1–3 層已由 `TSE`/`VENTURE`/`CDE` 攔截，不會因 `US/Eastern` 時區誤判）
5. **安全退路**：以上皆未命中時回傳 `MarketRegion.UNKNOWN`。

交易所區域表涵蓋：
- `US`：美股／ETF（`NYSE`、`NASDAQ`、`ISLAND`、`ARCA`、`AMEX`、`BATS`、`BYX`、`EDGX`、`EDGA`、`IEX`、`MEMX`、`PSX`、`BEX`、`CHX`、`NYSENAT`、`LTSE`、`DRCTEDGE`、`EDGEA`、`PEARL`、`PINK`、`OTCBB`、`VALUE`）、美選（`CBOE`、`CBOE2`、`OPRA`、`NASDAQOM`、`NASDAQBX`、`PHLX`、`ISE`、`BOX`、`MIAX`、`GEMINI`、`MERCURY`、`EMERALD`、`PSE`、`SAPPHIRE`）、美期（`CME`、`CBOT`、`ECBOT`、`NYMEX`、`COMEX`、`CFE`、`ICEUS`、`NYBOT`、`GLOBEX`、`CMECRYPTO`、`PAXOS`）。
- `CA`：`TSE`、`VENTURE`、`CDE`、`PURE`、`OMEGA`、`CHIXCA`、`ALPHA`、`LYNX`、`MATCHNOW`、`AEQUITAS`、`NEO`。
- `HK_APAC`：`SEHK`、`HKFE`、`SEHKNTL`、`SEHKSZSE`、`SEHKSTAR`、`SGX`、`KSE`、`NSE`、`BSE`、`TWSE`、`TAIFEX`、`SHSE`、`SZSE`。
- `JP`：`TSEJ`、`OSE.JPN`、`CHIXJ`、`JAPANNEXT`、`SBSH`。
- `AU`：`ASX`、`SNFE`、`CHIXAU`、`ASXCEN`。
- `EU`：`EUREX`、`DTB`、`SOFFEX`、`LSE`、`LSEETF`、`IBIS`、`IBIS2`、`FWB`、`FWB2`、`SWB`、`SWB2`、`GETTEX`、`GETTEX2`、`SBF`、`MONEP`、`AEB`、`FTA`、`BVME`、`IDEM`、`BM`、`MEFFRV`、`SWX`、`VIRTX`、`ICEEU`、`LIFFE`、`SFB`、`OMS`、`OMXNO`、`OSE`、`HEX`、`CPH`、`VSE`、`WSE`、`PRA`、`BUX`、`ENEXT.BE`、`LISB`、`TRQXEN`、`CHIXEN`、`BATEEN`、`DXEDE`、`TGATE`。

### Decision 3: 全場站位元遮罩與對稱配對規則

定義位元遮罩：
- `RESUB_US_TOP`：`usfarm`、`usfarm.nj`
- `RESUB_US_OPT`：`usopt`、`usopt.nj`
- `RESUB_US_FUTURE`：`usfuture`、`usfuture.nj`
- `RESUB_CASH`：`cashfarm`
- `RESUB_HK_APAC`：`hfarm`
- `RESUB_JP`：`jfarm`
- `RESUB_AU`：`afarm`
- `RESUB_CA`：`cafarm`
- `RESUB_EU`：`eufarm`、`eufarmnj`
- `RESUB_ALL_TOP`：其他未列舉場站

配對規則（設 `regionMatches(region, target) = (region == target || region == UNKNOWN)`）：
- `matchesTop(contract, region, mask)`：
  - `(mask & RESUB_ALL_TOP) != 0` → `true`
  - `secType == CASH` → `(mask & RESUB_CASH) != 0`
  - `secType == FUT` →
    - `((mask & RESUB_US_FUTURE) != 0 && regionMatches(region, US))`
    - 或任一非美區域遮罩命中對應 `regionMatches(region, <REG>)`
  - 其他非 `CASH`／非 `FUT` top（`STK`、`IND`、`BOND` 等）→
    - `((mask & RESUB_US_TOP) != 0 && regionMatches(region, US))`
    - 或任一非美區域遮罩命中對應 `regionMatches(region, <REG>)`
- `matchesOptionTop(contract, region, mask)`：
  - `(mask & RESUB_ALL_TOP) != 0` → `true`
  - `secType == FOP` →
    - `((mask & RESUB_US_FUTURE) != 0 && regionMatches(region, US))`
    - 或任一非美區域遮罩命中對應 `regionMatches(region, <REG>)`
  - `secType == OPT`（或其他 option top）→
    - `((mask & RESUB_US_OPT) != 0 && regionMatches(region, US))`
    - 或任一非美區域遮罩命中對應 `regionMatches(region, <REG>)`

此對稱結構保證：**任何 `UNKNOWN` 合約都會被所有能服務該 `SecType` 的場站涵蓋；任何已明確判定區域的合約只會被其專屬場站（與未知場站退路）重訂。**

## Risks / Trade-offs

- **[交易所清單未涵蓋的冷門市場]** → 第 4 層有 `timeZoneId` 兜底，仍無法判斷則落入 `MarketRegion.UNKNOWN`（被所有能服務該 `SecType` 的場站涵蓋），只會退化為多一次安全重訂，**絕不會漏救**。
- **[跨區雙重掛牌 `validExchanges` 衝突]** → 第 1 層 `exchange`（非 `SMART`）與第 2 層 `primaryExch` 皆優先於 `validExchanges`，且第 3 層遇到多區域衝突時不強行猜測，避免把主上市於他區的股票誤判為美股。

## Migration Plan

- 純內部程式碼重構與分區細化，無外部介面、Redis key 或訊息格式變更。
- 若需回滾，直接 revert 該變更即可。
