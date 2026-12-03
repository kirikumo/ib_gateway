# Tasks

## 1. 賣價希臘值寫入

- [x] 1.1 改 `OptionTopMktDataHandler.tickOptionComputation`。只在 `ASK_OPTION` 或 `DELAYED_ASK_OPTION`、`tickAttrib == 1`、且 `impliedVol`、`delta`、`optPrice`、`pvDividend`、`gamma`、`vega`、`theta`、`undPrice` 與 `Double.MAX_VALUE` 的 `Double.compare` 都不為 0 時，才組 JSON 並呼叫既有 `writeComputation`，key 為 `computationPrefixKey + ":Computation:Ask"`，TTL 仍由 `writeComputation` 設成 2764800。JSON 含這八個數值、`updateTime`（`System.currentTimeMillis()`）、`live`（`ASK_OPTION` 為 true，`DELAYED_ASK_OPTION` 為 false），不含 `lastTickTime`。拿掉 `:Computation:Model` 的寫入，不刪已存在的 Model key。`LAST_OPTION` 與 `DELAYED_LAST_OPTION` 的記憶體更新留在原處。行情分支維持 `if` / `else if`，不用 `switch (TickType)`。`writeComputation` 的 Redis 日誌維持不印。不改 `com.ib/`，不新增測試。驗證：讀這個方法，對照 spec 的六個 scenario，不合格的分支沒有 `writeComputation` 呼叫。
- [x] 1.2 用 Java 17 以上執行 `mvn -DskipTests compile`。驗證：結束碼為 0。
