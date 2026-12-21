# Spec Delta

## REMOVED Requirements

### Requirement: 任一行情場站收到 2104 時依資產與選擇權區域分區重訂先前送出的 top 訂閱
**Reason**: 原規則僅將選擇權二分為美區與非美區，未隔離不同區域的股票／指數與非美各區域選擇權，且未將非美區域期貨與期貨選擇權對應至其區域場站。
**Migration**: 見本變更中新增的 `任一行情場站收到 2104 時依市場區域與資產分區重訂先前送出的 top 訂閱`。

## ADDED Requirements

### Requirement: 任一行情場站收到 2104 時依市場區域與資產分區重訂先前送出的 top 訂閱
收到任一行情場站（含 `OK:<farm>`）的 `2104` 時，系統 SHALL 依市場區域與資產分區重訂送出時間早於或等於該批次最新 `2104` 的活躍訂閱並將 `SubTop` 寫回 `"1"`：`usfarm`／`usfarm.nj` 僅重訂美區（及未知區域）非 `CASH`／非 `FUT` top；`usopt`／`usopt.nj` 僅重訂美區（及未知區域）`OPT`；`usfuture`／`usfuture.nj` 僅重訂美區（及未知區域）`FUT` 與 `FOP`；`cashfarm` 僅重訂 `CASH`；`hfarm`、`jfarm`、`afarm`、`cafarm`、`eufarm`／`eufarmnj` 各自僅重訂所屬區域（及未知區域）的非 `CASH` top 與選擇權 top；未知場站重訂全部 top 與選擇權。無目標或斷線時不動作，且 MUST NOT 將 `SubTop`／`SubDepth` 改成 `"2"`。

#### Scenario: usfarm 或 usfarm.nj 2104 僅重訂美區股指 top 不重訂他區股票或選擇權
- **WHEN** 同時訂有美區股票／指數 top（如 `AAPL`、`CBOE:SPX`）、港／加／澳／歐／日股票 top、外匯 top、期貨 top 與選擇權 top，接著收到 `usfarm` 或 `usfarm.nj` 的 `2104`
- **THEN** 系統 MUST 僅重訂美區（及未知區域）的非 `CASH`／非 `FUT` top；其他區域股票 top、外匯 top、期貨 top 與任何選擇權 top MUST NOT 被重訂

#### Scenario: usopt 或 usopt.nj 2104 僅重訂美區與未知區域 OPT
- **WHEN** 同時訂有美區 `OPT`（包含無 `primaryExch` 的 `SMART` 美股選擇權如 SPXW）、非美區 `OPT`、期貨選擇權 `FOP` 與各區股票 top，接著收到 `usopt` 或 `usopt.nj` 的 `2104`
- **THEN** 系統 MUST 僅重訂美區（及未知區域）的 `OPT` 且 `SubTop` 為 `"1"`；非美區 `OPT`、美區 `FOP` 與各區股票 top MUST NOT 被重訂

#### Scenario: usfuture 或 usfuture.nj 2104 僅重訂美區與未知區域期貨及期貨選擇權
- **WHEN** 同時訂有美區 `FUT`／`FOP`（如 `CME`）、非美區 `FUT`／`FOP`（如 `HKFE` 或 `EUREX`）、股票 top 與 `OPT`，接著收到 `usfuture` 或 `usfuture.nj` 的 `2104`
- **THEN** 系統 MUST 僅重訂美區（及未知區域）的 `FUT` 與 `FOP`；非美區 `FUT`／`FOP`、股票 top 與 `OPT` MUST NOT 被重訂

#### Scenario: 非美區域場站 2104 僅重訂該區域股票、期貨與選擇權且不跨區干擾
- **WHEN** 同時訂有港亞太（`HK_APAC`）、日本（`JP`）、澳洲（`AU`）、加拿大（`CA`）、歐洲（`EU`）及美區（`US`）的股票、期貨與選擇權，接著收到其中單一場站（如 `jfarm`、`hfarm`、`afarm`、`cafarm` 或 `eufarm`）的 `2104`
- **THEN** 系統 MUST 僅重訂該場站對應區域（及未知區域）的非 `CASH` top（含當地股票、指數、期貨）與選擇權 top（含當地 `OPT`、`FOP`）；其他所有已判定區域的訂閱與 `CASH` top MUST NOT 被重訂

#### Scenario: cashfarm 2104 僅重訂外匯 top
- **WHEN** 同時訂有外匯（`CASH`）top 與各區股票、期貨、選擇權 top，接著收到 `cashfarm` 的 `2104`
- **THEN** 系統 MUST 僅重訂 `CASH` top；其他資產類型 MUST NOT 被重訂

#### Scenario: 未知區域合約與未知場站皆有零漏救退路
- **WHEN** 某合約詳情不足以判定區域（歸為未知區域）且收到對應該合約資產類型的任一區域場站 `2104`，或收到未列舉的新行情場站 `2104`
- **THEN** 系統 MUST 將該訂閱納入重訂，且無目標或已斷線時 MUST NOT 送出請求或將 `SubTop`／`SubDepth` 改為 `"2"`
