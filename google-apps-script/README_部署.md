# App 使用紀錄與 DNS 紀錄接收端

此 Apps Script 接收 AppSequencer 的啟動事件，以及從 RethinkDNS 備份在手機本機解析的 DNS 紀錄，只能寫入試算表 `1M5SnnZIulAPbIFZAgjQeqFYX6S4NYA6-blcEpq5TlM0` 的 `APP使用紀錄`、`DNS紀錄` 分頁。不提供讀取資料、匯出資料或遠端啟動 App 的 API。

`已送出啟動要求` 表示呼叫 Android 開啟 App 時沒有拋出例外，不保證目標 App 已顯示或內部工作成功。DNS 紀錄是 RethinkDNS 實際留存、且落在指定時間區間內的紀錄，不代表能捕捉 App 自行加密的所有 DNS，也不保證請求一定由該次流程造成。

## 首次部署

1. 使用具有上述試算表編輯權限的 Google 帳號建立 Apps Script 專案，將 `Code.gs` 貼入同名檔案。
2. 在「專案設定」開啟「在編輯器中顯示 appsscript.json」，以本資料夾的 `appsscript.json` 取代其內容。
3. 在函式選單選 `setup`，按「執行」，完成試算表權限授權。只需執行 `setup()`，不要直接在編輯器執行 `doPost()`。手機不需取得或傳送 Google OAuth token。
4. `setup()` 初始化 APP 標題、格式和篩選器，安全補齊 DNS 欄位，並在「專案設定 → 指令碼屬性」建立 `INGEST_TOKEN`。從該處複製密鑰到手機，不要貼進原始碼、網址、日誌或聊天。重跑不會輪替既有密鑰或刪除資料。
5. 選「部署 → 新增部署作業 → 網頁應用程式」，「執行身分」選「我／本人」，「誰可以存取」選「任何人」（允許未登入的手機存取）。這只讓接收端網址可連線，**不會將 Google Sheet 改為公開**。若 Workspace 禁止匿名網頁應用程式，需由管理員允許；不要改成公開 Sheet 規避。
6. 將以 `/exec` 結尾的部署網址及 `INGEST_TOKEN` 填入手機同步設定並儲存，再檢查同步結果與試算表。不要使用只供開發者測試的 `/dev` 網址。

OAuth 授權允許此專案存取試算表，不是 Google 層級的單一試算表限定權限；程式碼另行鎖定上述 ID 與兩個分頁。專案編輯者可修改程式及讀取指令碼屬性，請勿分享給不可信任的人。

## 既有 APP 接收端升級 DNS

1. 在**原本的 Apps Script 專案**更新 `Code.gs`，保留原 `INGEST_TOKEN` 與部署，不需重設手機 APP 同步。
2. 再執行一次 `setup()`。它核對 `DNS紀錄` 原 A:X 的 24 個標題，在 Y:AM 補上 15 欄；原資料、A:X 標題與既有 DNS 篩選器／凍結設定不覆寫。
3. 若 Y:AM 有不符預期的標題，或空標題下存在資料／公式，設定會拒絕覆蓋。先人工確認用途，不要直接刪除內容。已正確初始化的欄位不會重寫。
4. 選「部署 → 管理部署作業 → 編輯」，版本選「新版本」，再「部署」。只儲存程式碼不會更新既有 `/exec`。
5. 對 `/exec` 執行不帶密鑰的 GET，應看到下列 `features`。這只確認程式版本，不代表 Sheet 初始化或寫入權限正常；仍需由手機實際同步驗證。

```json
{"ok":true,"service":"app-usage-ingest","features":["app_usage","dns"]}
```

舊版不含 `kind` 的 APP POST 完全相容；也可帶 `kind: "app_usage"`。DNS 必須帶 `kind: "dns"`，兩種類型不可混在同一批，共用原 token 與 Script Lock。

## APP 欄位與契約

| 欄 | 標題 | 內容 |
| --- | --- | --- |
| A | 發生時間 | Asia/Taipei，`yyyy-MM-dd HH:mm:ss.SSS` 文字 |
| B | App 名稱 | `appName` |
| C | 套件名稱 | `packageName` |
| D | 來源 | 手動／排程 |
| E | 排程時間 | 同上格式，null 留空 |
| F | 步驟 | `stepIndex/stepCount` |
| G | 結果 | 已送出啟動要求／啟動失敗 |
| H | 錯誤訊息 | `error`，無錯誤用空字串 |
| I | 裝置 | `device` |
| J | 執行 ID | `runId` |
| K | 事件 ID | `eventId`，去重鍵 |
| L | 上傳時間 | 接收時間，Asia/Taipei |
| M | 原始時間戳（毫秒） | `occurredAt` 數字 |

```json
{
  "token": "YOUR_INGEST_TOKEN",
  "spreadsheetId": "1M5SnnZIulAPbIFZAgjQeqFYX6S4NYA6-blcEpq5TlM0",
  "events": [{
    "eventId": "a0bc4a0c-9b93-4329-80bd-d70c15c01565",
    "occurredAt": 1795910400000,
    "appName": "範例 App",
    "packageName": "com.example.app",
    "source": "manual",
    "scheduledAt": null,
    "stepIndex": 1,
    "stepCount": 2,
    "result": "launch_requested",
    "error": "",
    "runId": "7a9b8838-79bd-46a2-8f9a-9f9dcdfaa78c",
    "device": "Pixel 10 Pro"
  }]
}
```

- 範例事件欄位必填；APP 額外欄位不寫入表格。
- `eventId`、`runId`：1–128 字元，首字元限英數，後續限英數、`.`、`_`、`:`、`-`。
- `appName` 最長 128、`packageName` 255、`device` 256、`error` 2000 個 UTF-16 code unit。均不得含 NUL；除 `error` 外不得為空白字串。
- `occurredAt` 是整數 epoch 毫秒，範圍為 2000-01-01（含）至 2100-01-01（不含）UTC；`scheduledAt` 為同範圍整數或 `null`。不能傳秒或日期字串。
- `1 ≤ stepIndex ≤ stepCount ≤ 1000`，均為整數；`source` 限 `manual`／`scheduled`；`result` 限 `launch_requested`／`launch_failed`。

## DNS 原有 A:X 欄位

既有欄位順序與含義不變。日期保留為 Google Sheets 數字日期，顯示台北時間，格式 `yyyy-mm-dd hh:mm:ss.000`，不更動整份試算表時區。布林欄位在表格顯示「是／否」，原始 JSON 必須傳整數 `0`／`1`。

| 欄 | 原標題 | `data` 欄位 |
| --- | --- | --- |
| A | 查詢時間（台北） | `time` 轉台北數字日期 |
| B | 來源 App | `appName` |
| C | 查詢網域 | `queryStr` |
| D | 查詢類型 | `typeName` |
| E | 回覆 IP（全部） | `responseIps` |
| F | 回覆摘要 | `response` |
| G | DNS 伺服器 | `serverIP` |
| H | 延遲（毫秒） | `latency` |
| I | TTL（秒） | `ttl` |
| J | 傳輸狀態 | `status` |
| K | 快取命中 | `isCached` |
| L | 已封鎖 | `isBlocked` |
| M | 解析器 ID | `resolverId` |
| N | DNS 類型代碼 | `dnsType` |
| O | UID | `uid` |
| P | 套件名稱 | `packageName` |
| Q | 紀錄 ID | `id` |
| R | 原始時間戳（毫秒） | `time` 數字 |
| S | 封鎖清單 | `blockLists` |
| T | 上游封鎖 | `upstreamBlock` |
| U | 代理 ID | `proxyId` |
| V | 中繼伺服器 | `relayIP` |
| W | 區域 | `region` |
| X | 原始訊息 | `msg` |

## DNS 新增 Y:AM 欄位

| 欄 | 新標題 | 內容 |
| --- | --- | --- |
| Y | 事件 ID | `eventId`，去重鍵 |
| Z | 執行 ID | `runId` |
| AA | 區間開始（台北） | `windowStart` |
| AB | 區間結束（台北） | `windowEnd` |
| AC | 裝置 | `device` |
| AD | 擷取時間（台北） | `capturedAt` |
| AE | 上傳時間（台北） | 接收時間 |
| AF | 原始旗標 | `data.flag` |
| AG | 原始解析器 | `data.resolver` |
| AH | 回應時間（毫秒） | `data.responseTime` |
| AI | DNSSEC OK | `data.dnssecOk` |
| AJ | DNSSEC 驗證通過 | `data.dnssecValid` |
| AK | 封鎖目標 | `data.blockedTarget` |
| AL | ECH | `data.isEch` |
| AM | 封鎖原因 | `data.blockedReason` |

AA、AB、AD、AE 同樣使用台北數字日期。原始 31 欄都有對應欄，沒有把整個物件塞進單一儲存格。歷史列的 Y:AM 留空，不捏造事件 ID；它們不會自動與新匯入紀錄去重。

## DNS POST 契約

以下為示意事件；手機端應由穩定紀錄身分產生 SHA-256 `eventId`，重試不得產生新值。

```json
{
  "token": "YOUR_INGEST_TOKEN",
  "spreadsheetId": "1M5SnnZIulAPbIFZAgjQeqFYX6S4NYA6-blcEpq5TlM0",
  "kind": "dns",
  "events": [{
    "eventId": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
    "runId": "7a9b8838-79bd-46a2-8f9a-9f9dcdfaa78c",
    "windowStart": 1795910400000,
    "windowEnd": 1795910410000,
    "capturedAt": 1795910415000,
    "device": "Pixel 10 Pro",
    "data": {
      "id": 1, "uid": 10001, "appName": "範例 App", "packageName": "com.example.app",
      "queryStr": "example.com", "time": 1795910405000, "flag": "TW",
      "resolver": "CacheSystem:192.0.2.53", "latency": 25, "ttl": 300, "typeName": "IPv4",
      "isBlocked": 0, "blockLists": "", "serverIP": "192.0.2.53", "proxyId": "Base",
      "relayIP": "", "responseTime": 25, "response": "192.0.2.1", "status": "COMPLETE",
      "dnsType": 2, "responseIps": "192.0.2.1", "resolverId": "System", "msg": "no error",
      "upstreamBlock": 0, "region": "TPE", "isCached": 1, "dnssecOk": 1,
      "dnssecValid": 1, "blockedTarget": "", "isEch": 0, "blockedReason": ""
    }
  }]
}
```

- 事件欄位必填；`data` 必須恰有列出的 31 欄，不接受缺欄、額外欄、`null` 或型別轉換。
- `eventId` 為 64 位小寫十六進位；`runId` 為 UUID 的 `8-4-4-4-12` 十六進位格式；`device` 非空白且最長 256 個 UTF-16 code unit，不得含 NUL。
- `windowStart`、`windowEnd`、`capturedAt`、`data.time` 都是整數 epoch 毫秒，範圍 `[946684800000, 4102444800000)`；須滿足 `windowStart ≤ data.time < windowEnd ≤ capturedAt`。使用半開區間 `[windowStart, windowEnd)`。
- `id` 是 `0` 至 `9007199254740991` 的安全整數；`uid`、`dnsType`、`latency`、`responseTime` 是 `-1` 至 `2147483647`；`ttl` 是 `0` 至 `4294967295`。不得用數字字串或小數。
- `isBlocked`、`upstreamBlock`、`isCached`、`dnssecOk`、`dnssecValid`、`isEch` 必須是整數 `0` 或 `1`，不接受 JSON `true`／`false`。
- 下列 18 個文字欄位可為空字串，不得含 NUL。長度以 UTF-16 code unit 計算，超限整批拒絕，不會截斷：

| 文字欄位 | 上限 | 文字欄位 | 上限 |
| --- | ---: | --- | ---: |
| `appName` | 512 | `packageName` | 255 |
| `queryStr` | 1024 | `flag` | 64 |
| `resolver` | 2048 | `typeName` | 256 |
| `blockLists` | 8192 | `serverIP` | 2048 |
| `proxyId` | 256 | `relayIP` | 2048 |
| `response` | 32768 | `status` | 128 |
| `responseIps` | 16384 | `resolverId` | 1024 |
| `msg` | 8192 | `region` | 128 |
| `blockedTarget` | 2048 | `blockedReason` | 4096 |

## 傳輸、ACK 與重試

使用 HTTPS POST，`Content-Type: application/json; charset=utf-8`。密鑰只放 JSON body，不放 query string。每批 1–50 筆，**整個 UTF-8 body 不得超過 128 KiB（131072 bytes）**，即使單欄合法仍可能超過整批上限。手機應依位元組長度分批；超限單筆保持待傳並顯示錯誤，不得截斷或宣稱成功。

```json
{
  "ok": true,
  "spreadsheetId": "1M5SnnZIulAPbIFZAgjQeqFYX6S4NYA6-blcEpq5TlM0",
  "sheetName": "DNS紀錄",
  "acceptedEventIds": ["aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"]
}
```

APP ACK 的 `sheetName` 是 `APP使用紀錄`。接收端先驗證整批，再取得 Script Lock，在鎖內查事件 ID（APP 的 K 欄、DNS 的 Y 欄），一次批次寫入新列、flush 後回傳。重複 ID 保留先前內容不覆寫，仍列入 ACK；單批每個 ID 只列一次。手機只能將成功 ACK 且表 ID／分頁正確的 `acceptedEventIds` 標記已上傳，重試須沿用原 ID。

不要修改或刪除事件 ID 欄，否則破壞去重。文字以純文字格式和前置單引號防止公式注入，毫秒及其他數值仍保持數字。這不是任意資料庫交易：若 Google 在寫入後回報平台錯誤，應以相同 ID 重試，由去重避免新增第二份。

錯誤格式為 `{"ok":false,"error":"代碼","retryable":false}`：

- `invalid_request`、`invalid_json`、`payload_too_large`、`unauthorized`、`spreadsheet_mismatch`、`invalid_batch`、`invalid_kind`、`invalid_event`：修正請求或設定後再試。
- `setup_required`、`header_mismatch`：檢查初始化、分頁與標題，不要盲目重建或覆蓋資料。
- `dns_columns_not_empty`：`setup()` 發現 DNS 新增範圍已有資料／公式，需先人工處理。
- `busy`、`internal_error`：`retryable` 為 `true`，可稍後以原 ID 重送；回應不包含內部例外細節、資料列或密鑰。

Apps Script 的 JSON 回應不由本程式設定 HTTP status，不能只以 HTTP 200 判定成功。Content Service 會重新導向 `script.googleusercontent.com`，用戶端需按實際重新導向語意取得 JSON，不能將含 token 的 POST body 原封不動重新傳送到回應下載網址。平台錯誤或登入頁可能不是 JSON，都不能當作成功 ACK。

GET 不接受任何寫入、不回傳資料或密鑰。公開端點仍可能被濫用流量／執行配額，token 不能取代平台用量防護。

## 隱私與密鑰管理

- 只傳該次區間內的 DNS 列與必要識別資訊；**不可上傳整個 `.rbk`、設定、WireGuard 金鑰或其他資料庫**。備份含額外敏感資料，必須先在手機本機解析。
- 接收端不會直接讀取 Rethink、替換 VPN、啟動備份或設定排程。手機匯出仍受解鎖、無障礙權限與 Rethink 操作狀態限制。
- 輪替時在指令碼屬性改為高熵隨機值（建議兩個 UUID 串接），並更新手機。刪除 `INGEST_TOKEN` 會停止接收；再次執行 `setup()` 才產生新值。既有空字串屬性也不會被偷偷覆蓋。

## 本機測試

Node.js 18 以上，不需 npm 套件、不連 Google、不操作手機：

```powershell
node --test AppSequencer/google-apps-script/Code.test.cjs
```

測試模擬 SpreadsheetApp、PropertiesService、LockService，涵蓋 APP 相容性、DNS 39 欄映射、安全升級、完整驗證、token、去重、重疊請求、公式防護與 ACK。正式部署仍需部署者確認授權、重新導向及手機整合。

## 官方參考

- [Apps Script 網頁應用程式與執行身分](https://developers.google.com/apps-script/guides/web)
- [Content Service 與回應重新導向](https://developers.google.com/apps-script/guides/content)
- [Script Properties](https://developers.google.com/apps-script/reference/properties/properties-service)
- [Lock 與寫入後 flush](https://developers.google.com/apps-script/reference/lock/lock)
