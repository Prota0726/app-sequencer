App 定時啟動器 1.4

獨立 Android 專案：AppSequencer，套件 com.tawheedxd.appsequencer。
使用 Android Studio 開啟此資料夾；使用 SDK 36、JDK 17 以上與 Gradle 9.6.0。
支援 Android 8.1（API 27）以上。

使用方法
1. 開啟 App，依畫面說明允許「顯示在其他 App 上層」及「鬧鐘與提醒」。通知為建議權限。
2. 在「排程計畫」按「＋ 新增計畫」並輸入名稱；或選擇既有計畫、複製目前計畫。每個計畫分別選擇開始時間，可勾選每天重複；未勾選只執行一次。已過的時分安排於明天。
3. 按「＋ 加入 App」，可輸入部分名稱或套件名稱即時搜尋，不分大小寫、全半形與空白；清空搜尋會顯示全部 App。點選結果加入，再用上移、下移調整順序。
4. 每步可設定 1–3600 秒；最後一步不再等待。最多 20 個步驟，總等待上限 8 小時。
5. 按「儲存並啟用此計畫」。可再切換其他計畫設定，不會覆蓋或停用先前計畫。也可按「立即執行此計畫一次」，不改動未來排程。
6. 執行期間可從浮動倒數、通知或主畫面的「停止目前流程」停止。
7.「App 使用紀錄」會保存本啟動器送出的開啟要求；按「連接 Google 試算表」設定接收網址與密鑰，開啟同步後會自動補傳離線紀錄。
8. 選用「設定 DNS 自動匯出」，閱讀並接受說明，再親自到 Android 無障礙設定啟用「DNS 備份助手」。保留 RethinkDNS，並確認其 VPN 與本機日誌已啟用。
9. Google 接收程式需更新為本專案的新版 Code.gs，執行 setup 並更新原部署的版本；可沿用原 /exec 網址及密鑰，詳見 google-apps-script/README_部署.md。

手動 DNS 時段（例如操作 Exodus）
- 在主畫面「手動 DNS 紀錄」按「開始紀錄」，確認說明後可選擇只開始，或開始並開啟 Exodus。使用完畢後返回本 App，按「結束紀錄並上傳」。不必把 Exodus 放進排程，也不受最後一步後 60 秒限制。
- 起訖時間固定為 [開始確認時間, 結束確認時間)，包含該時段整支手機被 RethinkDNS 捕獲的 DNS，不只 Exodus。這不是匯款紀錄，無法據此認定交易內容或成功與否；不讀取錢包畫面、私鑰或助記詞。
- 本功能只保存時間範圍，實際 DNS 仍由 RethinkDNS 收集；請自行確認其 VPN 與 DNS 日誌持續開啟。快取、自有加密 DNS、VPN 中斷、尚未落盤或超過 RethinkDNS 保留期限的資料可能缺漏。請及時結束並匯出，不能保證完整還原整段操作。
- 同時只允許一個手動時段。切換 App、關閉畫面、程序重啟或手機重開機不會自動結束；再次開啟本 App 可繼續結束或取消。若時間被調回開始之前，保留時段並提示修正時間或取消，不猜測結束時間。
- 手動時段中暫緩 DNS 畫面自動匯出，並略過到期或手動要求的 App 啟動流程，避免打斷操作。每日計畫仍安排下一天；單次計畫不補跑。既有待傳資料可繼續背景上傳；手動結束／取消後恢復處理待匯出區間。
- 結束會先以同一筆資料庫交易保存固定區間並清除進行中狀態，再排入原匯出／上傳流程。離線或未解鎖會等待；設定關閉、權限不足或錯誤時保留區間，請依下方狀態修正並重試，不代表按下結束就已寫入 Google。
-「取消此時段」不建立新的上傳區間，不刪除 RethinkDNS 本機日誌、既有窗口或已傳資料；同時落在其他已完成區間的 DNS 仍可能上傳。
- 手動功能沿用現有 Google DNS 格式，不需要更新 Apps Script 或改動原排程設定。

預設例子：開啟 MAX → 等待 30 秒 → 開啟 XREX。
等待從送出開啟 App 指令起算，不會判斷 App 是否已完成載入。
同時只執行一個流程，另一個到期流程會記錄為略過，不會互相搶畫面。
各計畫的編輯草稿與已啟用排程分開保存；要套用修改，必須再次按「儲存並啟用此計畫」。

多計畫管理
- 最多 20 個具名計畫，每個可獨立設定 App 順序、等待秒數、開始時間及每日／單次。
- 升級會將原本草稿與已啟用排程保留在「預設計畫」，不改動其內容或原觸發時間。
- 新增與複製只建立未啟用的草稿；複製不會複製啟用狀態，避免意外重複執行。
- 按「選擇計畫」切換編輯；「目前狀態」列出全部已啟用計畫，而非只有正在編輯的計畫。
-「停用此計畫排程」只取消該計畫的未來觸發，保留草稿。刪除需確認，且至少保留一個計畫。
- 停用或刪除不停止已經開始的流程；要立即中止請按「停止目前流程」。紀錄與 Google／DNS 設定不會被刪除。
- 同時只執行一個流程；重疊的另一個計畫會略過，紀錄附計畫名稱。每日計畫仍安排下一天，單次計畫略過後不補執行。請自行錯開時間，Android 省電也可能將原本不同時間的鬧鐘延後到一起。
- 所有計畫共用已設定的使用紀錄與 DNS 自動上傳。DNS 匯出會避開任何即將執行的計畫，密集排程可能延後匯出，但不延長各次 DNS 收集區間。

執行條件與限制
- 手機必須已解鎖。若開始或執行途中發現鎖定，該次流程停止並記錄原因；不會繞過 PIN／指紋。
- 使用精準鬧鐘觸發首步，再由前景服務及單調時鐘計算後續間隔，避免逐步鬧鐘受到休眠頻率限制。
- 浮動控制列只顯示倒數與停止，不讀取其他 App 的畫面，也不點擊 App 內的任何按鈕。
- 某些 App 會隱藏上層視窗，此時可用通知停止。Android 仍可能因省電或廠牌政策延遲排程。
- 手機重開機後會恢復未過期的單次排程及每日排程；過期單次排程不補執行。
- 使用者強制停止 App 時，Android 會停止排程。請重新開啟本 App 並重新啟用排程。
- 使用紀錄只記錄本啟動器送出的 App 開啟要求與失敗，不監控使用者手動開啟的 App，也不讀取 App 內的操作。DNS 匯出是另行同意啟用的功能。
- 預設只保存在手機；啟用同步後會將發生時間、App 名稱／套件、手動或排程來源、步驟、結果、錯誤、裝置與識別碼傳至指定 Google 試算表，不上傳已安裝 App 清單。
-「已送出開啟指令」不保證目標 App 已顯示、完成載入或成功執行工作。手機鎖定等導致流程開始前取消的原因仍見原有執行紀錄。
- 無網路或上傳失敗時保留待傳紀錄；網路允許後由 Android 背景工作重試，可能因省電／額度而延遲，可按「立即同步」。只有伺服器確認的事件才標記為已上傳；已上傳紀錄在手機保留最近 1000 筆。
- App 使用紀錄固定寫入 PIXEL 10 Pro 試算表的「APP使用紀錄」；選用 DNS 功能另外寫入「DNS紀錄」。保留原 DNS 的 24 欄與既有資料，新版接收端只在右側追加識別及原始欄位。首次需依 google-apps-script/README_部署.md 完成 Apps Script 部署與授權；尚未設定時不會上傳。
- 同步密鑰僅儲存於 App 私有設定，不內建 Google 帳號權杖，也不參與備份或裝置轉移。刪除 App 資料或解除安裝會遺失尚未上傳的紀錄與同步設定。

DNS 自動匯出與限制
- 可按「測試 DNS 流程（只開系統設定）」驗證：只啟動系統設定，發出 example.com 隨機子網域查詢，保留真實使用／DNS 紀錄，不變動草稿或排程。無障礙助手已啟用時，請用這個按鈕做端到端測試；am instrument 會重啟 App 程序，可能使無障礙服務被 Android 標記中斷，需使用者重新關閉／開啟助手。
- 適用成功完成的定時與「立即執行」流程。取消、鎖定或啟動失敗不建立新收集區間。
- 原流程仍在送出最後一步要求後立即完成。另存固定區間 [第一個成功開啟要求, 最後一個成功要求 + 60 秒)，60 秒後由 Android 工作排程器等待適合時機匯出；省電或鎖定可能延後，但不擴大區間。
- 助手只在匯出期間讀取／操作 RethinkDNS 和系統檔案選擇器，不操作被排程 App 的內容。遇到陌生畫面、鎖定、新流程或逾時會停止，不能保證新版 RethinkDNS UI 永遠相容。
- 備份會暫停並重啟 RethinkDNS VPN，可能漏記期間的 DNS。手機須解鎖，匯出期間請勿切換畫面；若中斷或失敗，請親自確認 RethinkDNS 已恢復。助手不會切換 DNS 伺服器或取代 VPN。
- 原始 .rbk 包含設定及其他敏感資訊，只透過系統授權的專用 DocumentsProvider 寫入本 App 私有區，最多 128 MiB。僅解壓 rethink_logs.db 並讀取 DnsLogs 白名單欄位；不解壓偏好設定／WireGuard，處理後刪除原始檔與暫存資料庫。
- 匯入的是 RethinkDNS 當時的資料庫快照，不能保證包含所有尚未落盤的查詢。未被 RethinkDNS 捕獲、App 自有加密 DNS、VPN 停用期間或超過其保留期限的資料不會補出來。
- 包含區間內整支手機的 DNS，不將當時前景 App 或查詢網域猜成 DNS 來源。
- 來源 App 預設沿用 RethinkDNS 名稱。若為空白或「未命名／Unnamed（UID）」，匯入與待傳送出時會嘗試用 Android 的 UID 對照補上顯示名稱；不變動原 UID、套件欄位、查詢、回答、時間或事件識別碼。只有唯一可見套件、UID 相符、非共用 UID、查詢時間不早於該套件本次安裝時間、且原套件欄位沒有衝突才補名。不永久記住 UID 對照，避免解除安裝後 UID 被重用造成誤判；無法安全確認時保留原樣。
- 名稱補正沿用既有 Google 接收格式，不需重新部署 Apps Script。已經上傳的舊資料不會因重試自動改名；經查證與同意後可只校正試算表的來源 App 欄。
- DNS 事件依安裝識別碼及原始紀錄資訊穩定去重，重試不重複寫入；重疊區間共用的 DNS 只上傳一次，執行 ID 對應最先匯入的區間。
- 匯出與上傳分離，離線仍可先匯入，連線後補傳。只有 Google 明確確認才標記已上傳。關閉 DNS 或 Google 自動同步會停止上傳，不刪除待傳資料。
- 未支援 DNS 的舊 Google 部署、錯誤密鑰、格式拒絕或不熟悉的匯出畫面會顯示狀態並等待手動「重試 DNS 匯出／上傳」，避免不斷切畫面或重啟 VPN。
- 停止按鈕只停止助手操作，不撤銷 RethinkDNS 已開始的備份工作。已儲存的排程與草稿不因 DNS 設定而改動。

建置與驗證
gradlew.bat :app:assembleDebug :app:assembleDebugAndroidTest :app:lintDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk

建議以隔離套件執行測試，避免 instrumentation 重啟正式 App 的 DNS 備份助手：
gradlew.bat "-PvalidationApplicationId=com.tawheedxd.appsequencer.validation" :app:assembleDebug :app:assembleDebugAndroidTest
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w com.tawheedxd.appsequencer.validation.test/com.tawheedxd.appsequencer.CoreTests
測試不需設定 Google 同步、無障礙或鬧鐘權限；測試完成可移除這兩個 .validation 套件。
已安裝 Exodus 時，可加 -e identitySmoke true 執行真實套件名稱對照測試，只查安裝資訊，不開啟錢包、不查詢 DNS、不上傳測試資料。
之後必須省略 validationApplicationId 重新建置，才是提供使用者更新的正式套件 APK。

接收端離線測試：node --test google-apps-script/Code.test.cjs
可選實機啟動測試（先解鎖手機並確定沒有執行中的流程）：
adb shell am instrument -w -e launchSmoke true com.tawheedxd.appsequencer.test/com.tawheedxd.appsequencer.CoreTests
這會實際開啟一次系統設定並留下正式使用紀錄，不改動既有草稿或排程；若 DNS 已啟用也會排入一個 DNS 區間。預設測試只用隔離資料庫與合成備份。

官方技術依據
https://developer.android.com/guide/components/activities/secure-bal
https://developer.android.com/develop/background-work/services/alarms
https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start
https://developer.android.com/develop/background-work/services/fgs/service-types#special-use
