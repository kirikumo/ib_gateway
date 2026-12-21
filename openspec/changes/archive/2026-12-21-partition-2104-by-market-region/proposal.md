# Proposal

## Why

目前 `code:2104` 僅將選擇權二分法為美區與非美區，導致各區域股票與指數（`STK`／`IND`）在任一股指場站（如 `jfarm`、`afarm`、`eufarm`、`hfarm`、`cafarm`、`usfarm`）收到 `2104` 時仍會全體互相重訂，非美各區域選擇權之間也會互相重訂；此外，非美區域期貨與期貨選擇權（如港期 `HKFE`、歐期 `EUREX`、日經 `OSE.JPN`、澳期 `SNFE`、加期 `CDE`）實際歸屬各自區域場站而非 `usfuture`，原本的 `FUT`／`FOP` 分類反而會漏救非美期貨。需將區域分類升級為涵蓋所有 top 與選擇權 top 的統一市場區域（`MarketRegion`），在不寫死幣別且保留 `UNKNOWN` 安全退路的前提下徹底消除跨區域誤重訂並補齊非美期貨恢復。

## What Changes

- **升級為統一市場區域分類（`MarketRegion`）並同時套用於 `TopMktDataHandler` 與 `OptionTopMktDataHandler`**：
  - 將原本僅供選擇權使用的 `OptionRegion` 升級為共用的 `MarketRegion`（`US`、`CA`、`HK_APAC`、`JP`、`AU`、`EU`、`UNKNOWN`）。
  - 依嚴格 5 層優先序判定合約區域（不寫死幣別）：(1) 合約明確非 `SMART` 的 `exchange`；(2) 合約詳情與合約上的 `primaryExch`；(3) 合約詳情的 `validExchanges`（若跨多個不同區域則不猜測）；(4) 合約詳情的 `timeZoneId`；(5) 無法判定時退回 `UNKNOWN`。
- **將 `2104` 場站分區細化為全區域一對一對應（含非美期貨／期貨選擇權與 `UNKNOWN` 安全退路）**：
  - `usfarm`／`usfarm.nj`：僅重訂 `US`（及 `UNKNOWN`）的非 `CASH`／非 `FUT` top（如美股、美指）。
  - `usopt`／`usopt.nj`：僅重訂 `US`（及 `UNKNOWN`）的 `OPT` 選擇權 top。
  - `usfuture`／`usfuture.nj`：僅重訂 `US`（及 `UNKNOWN`）的 `FUT` top 與 `FOP` 選擇權 top。
  - `cashfarm`：僅重訂 `CASH` top（不限區域）。
  - 區域綜合場站（`hfarm` → `HK_APAC`、`jfarm` → `JP`、`afarm` → `AU`、`cafarm` → `CA`、`eufarm`／`eufarmnj` → `EU`）：僅重訂該區域（及 `UNKNOWN`）的所有非 `CASH` top（含當地股票、指數、期貨）與選擇權 top（含當地 `OPT` 與 `FOP`）。
  - 未列舉的未知場站：維持安全退回重訂全部 top 與選擇權 top。

## Capabilities

### New Capabilities

（無新增 capability）

### Modified Capabilities

- `market-data-subscription`: 將 `2104` 重訂的場站分區規則升級為涵蓋美、加、港亞太、日、澳、歐全區域的股票、指數、選擇權與期貨／期貨選擇權一對一隔離，並以 `UNKNOWN` 區域與未知場站作為零漏救退路。

## Impact

- Affected code:
  - `src/main/java/com/avalok/ib/GatewayController.java`
  - `src/main/java/com/avalok/ib/handler/TopMktDataHandler.java`
  - `src/main/java/com/avalok/ib/handler/OptionTopMktDataHandler.java`
- Affected specs:
  - `openspec/specs/market-data-subscription/spec.md`
- External behavior / Redis & TWS impact:
  - 單一區域場站（如 `jfarm`、`afarm`、`eufarm`、`hfarm`、`cafarm`、`usfarm`）喚醒或閃斷恢復時，不再重訂其他區域正在串流的股票、指數、期貨與選擇權。
  - 非美區域期貨與期貨選擇權（如 `HKFE`、`EUREX`、`OSE.JPN`、`SNFE`、`CDE`）在所屬區域場站收到 `2104` 時也能自動恢復。
