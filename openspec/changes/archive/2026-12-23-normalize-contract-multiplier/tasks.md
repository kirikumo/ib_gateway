# Tasks

## 1. 合約乘數去尾零正規化

- [x] 1.1 在 `IBContract.java` 新增 `normalizeMultiplier(String)`（使用 `BigDecimal.stripTrailingZeros().toPlainString()` 去除小數尾零，保留 `null`、空字串與非數字原字串）並覆寫 `multiplier(String)`，確認所有建構與複製路徑皆經由該入口並通過 `mvn test-compile`

## 2. 風控 pair 選擇權行權價保留有效小數位

- [x] 2.1 在 `RmPair.java` 新增 `strikeToken(double)`（`BigDecimal.valueOf(strike).stripTrailingZeros()` 並於 `scale < 1` 時補一位 `.0`，以 `toPlainString()` 輸出）取代 `String.format(Locale.US, "%.1f", c.strike())`，並同步更新 `doc/ibkr_risk_feed.md` 的 `strike` 格式說明

## 3. 驗證與變更檢查

- [x] 3.1 以 Java 17 執行 `mvn test` 確認既有全部 JUnit 4 測試通過，並檢查 `git diff` 與 `openspec validate` 確認未改動 `src/main/java/com/ib/` 且所有變更符合規範
