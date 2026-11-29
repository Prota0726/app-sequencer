# App Sequencer

**App 定時啟動器 · v1.4**

An Android app for scheduled app launching, launch-request logging, and time-scoped DNS log export through RethinkDNS.

## 功能

- 多個獨立排程計畫，依指定順序與間隔開啟 App。
- 將本啟動器發出的 App 開啟要求同步至 Google Sheets。
- 計畫完成後，匯出第一個 App 開啟要求至最後一個要求後 60 秒的 DNS 紀錄。
- 手動 DNS 時段：開始紀錄，可選擇開啟 Exodus；完成操作後返回本 App，結束時段並安排上傳。
- 離線待傳、確認回覆後才標記成功，重試時依事件 ID 去重。

## 使用與限制

完整操作說明見 [README_繁中.txt](README_繁中.txt)；Google 接收端部署見 [README_部署.md](google-apps-script/README_部署.md)。

DNS 資料由 RethinkDNS 實際收集。本 App 只選取時間範圍與匯出，不讀取錢包畫面、私鑰、助記詞或交易內容。紀錄包含時段內整支手機被捕獲的 DNS，不只 Exodus，也不能用來證明特定匯款成功。VPN 中斷、快取、自有加密 DNS、尚未落盤或逾期日誌可能造成缺漏。

手動時段進行中會暫緩自動匯出，並略過到期的 App 啟動計畫，不補跑。結束後才排入匯出與上傳；手機鎖定、離線或權限問題可能延後處理。

## 專案結構

- `app/`：Android 程式與隔離測試。
- `google-apps-script/`：Google Sheets 接收服務、部署文件與離線測試。
- `gradle/`、`gradlew`、`gradlew.bat`：Gradle Wrapper。

## 建置

使用 Android Studio 開啟此目錄，安裝 Android SDK 36，並使用相容的 JDK（17 以上）。Android 最低版本為 8.1（API 27）。

```powershell
.\gradlew.bat :app:assembleDebug :app:lintDebug
```

Debug APK 產生於 `app/build/outputs/apk/debug/app-debug.apk`。`local.properties`、本機 SDK 路徑、建置產物與簽章密鑰不納入版本控制。

測試方式見繁體中文說明。實機 instrumentation 請使用獨立的 `validationApplicationId`，不要重啟已啟用 DNS 備份助手的正式 App。Google 接收端測試可執行：

```powershell
node --test google-apps-script/Code.test.cjs
```

## 隱私與設定

這是個人客製專案的私人程式碼備份。原始碼保留既有 Google 試算表 ID 與分頁連結；它們不是登入密鑰，但在公開或分享程式前仍應檢查並替換。

`INGEST_TOKEN` 由 Google Apps Script 的指令碼屬性保存，手機端透過設定輸入；不要寫入原始碼或提交到 Git。此儲存庫不應包含手機 DNS／使用紀錄、RethinkDNS 備份、OAuth 權杖或錢包資料。即使是私人儲存庫，也不要提交密鑰。
