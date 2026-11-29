package com.tawheedxd.appsequencer

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.TimePickerDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.SearchView
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var store: SequenceStore
    private lateinit var draft: Sequence
    private lateinit var planId: String
    private lateinit var planButton: Button
    private lateinit var planStatusText: TextView
    private lateinit var stepList: LinearLayout
    private lateinit var timeButton: Button
    private lateinit var repeatCheck: CheckBox
    private lateinit var statusText: TextView
    private lateinit var logText: TextView
    private lateinit var permissionText: TextView
    private lateinit var usageStatusText: TextView
    private lateinit var usageHistoryText: TextView
    private lateinit var dnsStatusText: TextView
    private lateinit var manualDnsStatusText: TextView
    private lateinit var manualDnsStartButton: Button
    private lateinit var manualDnsFinishButton: Button
    private lateinit var manualDnsCancelButton: Button
    private var manualDnsSession: ManualDnsSession? = null
    private var manualDnsStateKnown = false
    private var manualDnsReadError = ""
    private var manualDnsNotice = ""
    private var lastUsageRefresh = 0L
    private val dnsStatusExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val dnsStatusLoading = java.util.concurrent.atomic.AtomicBoolean(false)
    private val waitEditors = mutableListOf<EditText?>()
    private val ink = Color.rgb(25, 48, 48)
    private val accent = Color.rgb(22, 107, 98)
    private val refresh = object : Runnable {
        override fun run() { refreshStatus(); handler.postDelayed(this, 1000) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = SequenceStore(this)
        val restoredId = savedInstanceState?.getString("plan_id")
        planId = store.plans().firstOrNull { it.id == restoredId }?.id ?: store.selectedPlan().id
        store.selectPlan(planId)
        draft = if (restoredId == planId) Sequence.decode(savedInstanceState?.getString("draft")) ?: store.draft(planId)
            else store.draft(planId)
        manualDnsNotice = savedInstanceState?.getString("manual_dns_notice").orEmpty()
        DnsExportBridge.recoverInterrupted(this)
        buildScreen()
    }

    override fun onResume() {
        super.onResume()
        if (store.plans().none { it.id == planId }) loadPlan(store.selectedPlan().id)
        reloadManualDnsSession()
        lastUsageRefresh = 0L
        UsageSync.schedule(this)
        DnsAutomation.schedule(this)
        handler.removeCallbacks(refresh)
        handler.post(refresh)
    }

    override fun onPause() {
        saveDraftIfValid()
        handler.removeCallbacks(refresh)
        super.onPause()
    }

    override fun onDestroy() {
        dnsStatusExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        saveDraftIfValid()
        outState.putString("draft", draft.encode())
        outState.putString("plan_id", planId)
        outState.putString("manual_dns_notice", manualDnsNotice)
        super.onSaveInstanceState(outState)
    }

    private fun buildScreen() {
        val scroll = ScrollView(this).apply { isFillViewport = true; clipToPadding = true }
        val body = column().apply { setPadding(dp(20), dp(18), dp(20), dp(28)) }
        scroll.addView(body)
        scroll.setOnApplyWindowInsetsListener { view, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            } else {
                view.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            }
            insets
        }
        setContentView(scroll)
        body.addView(label("APP SEQUENCER", 12, accent, true))
        body.addView(label("App 定時啟動器", 29, ink, true).apply { setPadding(0, dp(8), 0, dp(8)) })
        body.addView(label("選好順序，時間到了自動幫你開啟。", 15))

        val statusCard = card(body)
        statusCard.addView(label("目前狀態", 17, ink, true))
        statusText = label("尚未設定排程", 14)
        statusCard.addView(statusText)
        statusCard.addView(button("停止目前流程") { SequenceService.stop(); refreshStatus() })

        val manualDnsCard = card(body)
        manualDnsCard.addView(label("手動 DNS 紀錄", 19, ink, true))
        manualDnsCard.addView(label("開始後自行使用 App，回到這裡結束時段。鎖定、切換 App 或手機重啟後，開始時間仍保留，不會自動結束。", 13))
        manualDnsStatusText = label("正在讀取手動時段…", 14)
        manualDnsCard.addView(manualDnsStatusText)
        manualDnsStartButton = button("開始紀錄", true) { confirmStartManualDns() }.apply { isEnabled = false }
        manualDnsFinishButton = button("結束紀錄並上傳", true) { confirmFinishManualDns() }.apply { visibility = View.GONE }
        manualDnsCancelButton = button("取消這個手動時段") { confirmCancelManualDns() }.apply { visibility = View.GONE }
        manualDnsCard.addView(manualDnsStartButton)
        manualDnsCard.addView(manualDnsFinishButton)
        manualDnsCard.addView(manualDnsCancelButton)
        manualDnsCard.addView(label("只定義全手機 DNS 收集時間，不讀取錢包畫面或匯款內容，不保證封包完整。期間到期的啟動計畫會略過、不補跑，並暫緩 DNS 自動匯出；RethinkDNS VPN 與 DNS 日誌仍須開啟。", 12))

        val plansCard = card(body)
        plansCard.addView(label("排程計畫", 19, ink, true))
        planButton = button("選擇計畫", true) { choosePlan() }
        plansCard.addView(planButton)
        planStatusText = label("", 13)
        plansCard.addView(planStatusText)
        val createActions = LinearLayout(this)
        createActions.addView(button("＋ 新增計畫") { createPlan(false) }, LinearLayout.LayoutParams(0, -2, 1f))
        createActions.addView(button("複製此計畫") { createPlan(true) }, LinearLayout.LayoutParams(0, -2, 1f))
        plansCard.addView(createActions)
        val editActions = LinearLayout(this)
        editActions.addView(button("重新命名") { renamePlan() }, LinearLayout.LayoutParams(0, -2, 1f))
        editActions.addView(button("刪除此計畫") { deletePlan() }, LinearLayout.LayoutParams(0, -2, 1f))
        plansCard.addView(editActions)
        plansCard.addView(label("最多 20 個計畫，可各自啟用。切換計畫不會停用其他排程；下方只編輯目前計畫。時間重疊時只執行一個流程，另一個會略過並留下紀錄。", 12))

        val settingsCard = card(body)
        settingsCard.addView(label("1. 開始時間", 19, ink, true))
        timeButton = button(timeLabel()) {
            TimePickerDialog(this, { _, hour, minute ->
                draft = draft.copy(hour = hour, minute = minute)
                timeButton.text = timeLabel()
                saveDraftIfValid()
            }, draft.hour, draft.minute, true).show()
        }
        settingsCard.addView(timeButton)
        repeatCheck = CheckBox(this).apply { text = "每天同一時間重複"; isChecked = draft.daily; setTextColor(ink) }
        settingsCard.addView(repeatCheck)
        settingsCard.addView(label("未勾選時只執行一次；時間已過會安排在明天。", 12))

        val stepsCard = card(body)
        stepsCard.addView(label("2. App 順序與等待時間", 19, ink, true))
        stepsCard.addView(label("等待秒數從送出開啟指令開始計算。", 12))
        stepList = column()
        stepsCard.addView(stepList)
        renderSteps()
        stepsCard.addView(button("＋ 加入 App") { chooseApp() })
        stepsCard.addView(button("儲存並啟用此計畫", true) { schedule() })
        stepsCard.addView(button("立即執行此計畫一次") { runNow() })
        stepsCard.addView(button("停用此計畫排程") {
            runCatching { SequenceScheduler.cancel(this, planId); store.log("已停用「${currentPlan().name}」排程") }
                .onFailure { toast("取消失敗：${it.message}") }
            refreshStatus()
        })
        stepsCard.addView(label("草稿自動保存；修改已啟用計畫後，須再按「儲存並啟用此計畫」才會更新排程。停用不刪除計畫，也不停止正在執行的流程。", 12))

        val permissionsCard = card(body)
        permissionsCard.addView(label("3. 首次使用設定", 19, ink, true))
        permissionText = label("", 13)
        permissionsCard.addView(permissionText)
        permissionsCard.addView(button("設定上層顯示權限") { overlaySettings() })
        permissionsCard.addView(button("設定鬧鐘與提醒") { alarmSettings() })
        permissionsCard.addView(button("允許執行狀態通知") {
            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 11)
            } else toast("已允許通知")
        })
        permissionsCard.addView(label("執行時請先解鎖手機。流程會顯示倒數與停止按鈕，並在執行期間盡量保持螢幕開啟。\n啟動流程只開啟 App，不會操作登入或交易；選用的 DNS 備份助手只操作 RethinkDNS 與系統檔案選擇畫面。", 13))

        val usageCard = card(body)
        usageCard.addView(label("4. App 使用紀錄", 19, ink, true))
        usageCard.addView(label("記錄本啟動器何時要求開啟哪個 App。啟用同步後，離線時先儲存，連線後自動補傳至「APP使用紀錄」。", 13))
        usageStatusText = label("", 13)
        usageCard.addView(usageStatusText)
        usageCard.addView(button("連接 Google 試算表") { configureUsageSync() })
        usageCard.addView(button("立即同步使用紀錄") {
            if (!UsageSyncSettings(this).enabled) {
                toast("請先連接試算表並啟用同步。")
            } else {
                UsageSync.schedule(this, force = true)
                lastUsageRefresh = 0L
                refreshStatus()
                toast("已要求同步，請查看同步狀態；無網路時會保留紀錄。")
            }
        })
        usageCard.addView(button("開啟使用紀錄試算表") {
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(USAGE_SHEET_URL))) }
                .onFailure { toast("找不到可開啟試算表的應用程式。") }
        })
        usageHistoryText = label("", 12).apply { setTextIsSelectable(true) }
        usageCard.addView(usageHistoryText)
        usageCard.addView(label("「已送出開啟指令」表示已呼叫 Android 開啟功能且未回報例外，不保證目標 App 已顯示或載入完成。只記錄由本啟動器發出的開啟要求。", 12))

        val dnsCard = card(body)
        dnsCard.addView(label("5. DNS 自動匯出與上傳", 19, ink, true))
        dnsCard.addView(label("保留 RethinkDNS。成功完成定時或立即啟動流程後，擷取第一個 App 開啟要求至最後一個要求後 60 秒的手機 DNS；手動紀錄則使用你確認的開始／結束時間。查詢與回答寫入「DNS紀錄」，不代表每筆都來自當時開啟的 App。", 13))
        dnsStatusText = label("", 13)
        dnsCard.addView(dnsStatusText)
        dnsCard.addView(button("設定 DNS 自動匯出") { configureDns() })
        dnsCard.addView(button("啟用 DNS 備份助手權限") {
            openSettings(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        dnsCard.addView(button("測試 DNS 流程（只開系統設定）") { testDnsFlow() })
        dnsCard.addView(button("重試 DNS 匯出／上傳") {
            if (!DnsSettings(this).enabled) toast("請先啟用 DNS 自動匯出。")
            else {
                DnsAutomation.schedule(this, true)
                lastUsageRefresh = 0L
                refreshStatus()
                toast("已要求重試既有 DNS 區間；不會擴大收集時間。")
            }
        })
        dnsCard.addView(button("停止目前 DNS 畫面操作") {
            DnsExportBridge.cancel(this, "使用者停止 DNS 自動操作；請確認 RethinkDNS VPN 狀態。")
        })
        dnsCard.addView(button("開啟 DNS 紀錄試算表") {
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(DNS_SHEET_URL))) }
                .onFailure { toast("找不到可開啟試算表的應用程式。") }
        })
        dnsCard.addView(label("匯出需要手機解鎖，會切換畫面並短暫重啟 VPN，期間可能漏記。系統省電可能延後工作；不延長收集區間。完整備份只暫存在本 App 私有區，僅擷取 DNS 欄位後刪除，不上傳設定或金鑰。需先部署支援 DNS 的 Google 接收程式。", 12))

        val historyCard = card(body)
        historyCard.addView(label("最近執行紀錄", 18, ink, true))
        logText = label("", 12).apply { setTextIsSelectable(true) }
        historyCard.addView(logText)
    }

    private fun currentPlan(): SequencePlan = store.plans().first { it.id == planId }

    private fun preserveDraft(): Boolean {
        val current = readDraft() ?: return false
        return runCatching { store.saveDraft(current, planId); draft = current }
            .onFailure { toast("草稿儲存失敗：${it.message}") }.isSuccess
    }

    private fun loadPlan(id: String) {
        store.selectPlan(id)
        planId = id
        draft = store.draft(id)
        timeButton.text = timeLabel()
        repeatCheck.isChecked = draft.daily
        renderSteps()
        refreshStatus()
    }

    private fun choosePlan() {
        if (!preserveDraft()) return
        val plans = store.plans()
        val titles = plans.map { plan ->
            val schedule = plan.schedule
            "${plan.name}${if (plan.id == planId) "（目前）" else ""}\n" +
                if (schedule == null) "未啟用 · ${plan.draft.steps.size} 個 App"
                else "${formatTime(schedule.at)} · ${if (schedule.sequence.daily) "每日" else "單次"} · ${schedule.sequence.steps.size} 個 App"
        }.toTypedArray()
        AlertDialog.Builder(this).setTitle("選擇要編輯的計畫")
            .setItems(titles) { _, position ->
                runCatching { loadPlan(plans[position].id) }.onFailure { toast("切換失敗：${it.message}") }
            }.setNegativeButton("取消", null).show()
    }

    private fun requestPlanName(title: String, initial: String, save: (String) -> Unit) {
        val input = EditText(this).apply {
            setSingleLine(true)
            setText(initial)
            selectAll()
            hint = "例如：早上錢包、晚間交易所"
            contentDescription = "排程計畫名稱"
            filters = arrayOf(android.text.InputFilter.LengthFilter(40))
        }
        val content = column().apply { setPadding(dp(20), dp(8), dp(20), 0); addView(input) }
        val dialog = AlertDialog.Builder(this).setTitle(title).setView(content)
            .setPositiveButton("儲存", null).setNegativeButton("取消", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                runCatching { save(input.text.toString().trim()) }
                    .onSuccess { dialog.dismiss() }
                    .onFailure { input.error = it.message ?: "無法儲存計畫" }
            }
        }
        dialog.show()
    }

    private fun createPlan(copyCurrent: Boolean) {
        if (!preserveDraft()) return
        if (store.plans().size >= 20) { toast("最多可儲存 20 個計畫。"); return }
        val sequence = if (copyCurrent) draft else Sequence.default().copy(steps = emptyList(), daily = false)
        requestPlanName(if (copyCurrent) "複製計畫（不會自動啟用）" else "新增計畫", "") { name ->
            loadPlan(store.createPlan(name, sequence).id)
        }
    }

    private fun renamePlan() {
        val editingId = planId
        requestPlanName("重新命名計畫", currentPlan().name) { name ->
            store.renamePlan(editingId, name)
            refreshStatus()
        }
    }

    private fun deletePlan() {
        if (store.plans().size == 1) { toast("至少保留一個計畫；可以停用或修改此計畫。"); return }
        val plan = currentPlan()
        AlertDialog.Builder(this).setTitle("刪除「${plan.name}」？")
            .setMessage("刪除此計畫的草稿與未來排程，無法復原。其他計畫、使用／DNS 紀錄不受影響；不會停止正在執行的流程。")
            .setPositiveButton("刪除") { _, _ ->
                runCatching { SequenceScheduler.delete(this, plan.id); loadPlan(store.selectedPlan().id) }
                    .onFailure { toast("刪除失敗：${it.message}") }
            }.setNegativeButton("取消", null).show()
    }

    private fun renderSteps() {
        stepList.removeAllViews()
        waitEditors.clear()
        draft.steps.forEachIndexed { index, step ->
            val row = column().apply { setPadding(0, dp(14), 0, dp(8)) }
            row.addView(label("${index + 1}. ${step.label}", 17, ink, true))
            val controls = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            if (index < draft.steps.lastIndex) {
                controls.addView(label("等待 ", 14))
                val editor = EditText(this).apply {
                    id = View.generateViewId()
                    inputType = InputType.TYPE_CLASS_NUMBER
                    setSingleLine(true)
                    setText(step.waitSeconds.toString())
                    textSize = 16f
                    contentDescription = "${step.label} 後等待秒數"
                    setSelectAllOnFocus(true)
                }
                controls.addView(editor, LinearLayout.LayoutParams(dp(75), dp(48)))
                controls.addView(label(" 秒後開啟下一個", 13))
                waitEditors.add(editor)
            } else {
                controls.addView(label("最後一個 App，送出開啟要求後流程結束", 13))
                waitEditors.add(null)
            }
            row.addView(controls)
            val actions = LinearLayout(this)
            actions.addView(smallButton("上移", index > 0) { move(index, index - 1) }, LinearLayout.LayoutParams(0, dp(44), 1f))
            actions.addView(smallButton("下移", index < draft.steps.lastIndex) { move(index, index + 1) }, LinearLayout.LayoutParams(0, dp(44), 1f))
            actions.addView(smallButton("移除", true) {
                val current = readDraft() ?: return@smallButton
                draft = current.copy(steps = current.steps.filterIndexed { position, _ -> position != index })
                store.saveDraft(draft, planId)
                renderSteps()
            }, LinearLayout.LayoutParams(0, dp(44), 1f))
            row.addView(actions)
            stepList.addView(row)
        }
        if (draft.steps.isEmpty()) stepList.addView(label("尚未加入 App，請按下方按鈕新增。", 14))
    }

    private fun move(from: Int, to: Int) {
        val current = readDraft() ?: return
        val steps = current.steps.toMutableList()
        java.util.Collections.swap(steps, from, to)
        draft = current.copy(steps = steps)
        store.saveDraft(draft, planId)
        renderSteps()
    }

    private fun chooseApp() {
        val current = readDraft() ?: return
        if (current.steps.size >= 20) { toast("最多 20 個步驟"); return }
        val apps = AppCatalog.installed(this)
        if (apps.isEmpty()) { toast("找不到可開啟的 App"); return }
        var filteredApps = apps
        val adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, apps.map { it.label }.toMutableList())
        adapter.setNotifyOnChange(false)
        val results = ListView(this).apply { this.adapter = adapter }
        val emptyMessage = label("找不到符合的 App", 15).apply { gravity = Gravity.CENTER }
        val search = SearchView(this).apply {
            isIconifiedByDefault = false
            queryHint = "搜尋 App（名稱／套件）"
            maxWidth = Int.MAX_VALUE
            setOnQueryTextListener(object : SearchView.OnQueryTextListener {
                override fun onQueryTextSubmit(query: String?) = true
                override fun onQueryTextChange(newText: String?): Boolean {
                    filteredApps = AppCatalog.search(apps, newText.orEmpty())
                    adapter.clear()
                    adapter.addAll(filteredApps.map { it.label })
                    adapter.notifyDataSetChanged()
                    results.setSelection(0)
                    return true
                }
            })
        }
        val content = column().apply {
            isFocusableInTouchMode = true
            setPadding(dp(12), 0, dp(12), 0)
            addView(search, LinearLayout.LayoutParams(-1, -2))
            val resultArea = FrameLayout(this@MainActivity).apply {
                addView(results, FrameLayout.LayoutParams(-1, -1))
                addView(emptyMessage, FrameLayout.LayoutParams(-1, -1))
            }
            addView(resultArea, LinearLayout.LayoutParams(-1, dp(280), 1f))
        }
        results.emptyView = emptyMessage
        val dialog = AlertDialog.Builder(this).setTitle("選擇要開啟的 App")
            .setView(content).setNegativeButton("取消", null).create()
        results.setOnItemClickListener { _, _, position, _ ->
            draft = current.copy(steps = current.steps + filteredApps[position])
            store.saveDraft(draft, planId)
            renderSteps()
            dialog.dismiss()
        }
        dialog.show()
    }

    private fun readDraft(showError: Boolean = true): Sequence? {
        val steps = draft.steps.mapIndexed { index, step ->
            val value = waitEditors.getOrNull(index)?.text?.toString()?.toIntOrNull()
            if (waitEditors.getOrNull(index) != null && (value == null || value !in 1..3600)) {
                if (showError) toast("${step.label} 的等待時間請輸入 1 至 3600 秒。")
                return null
            }
            step.copy(waitSeconds = value ?: step.waitSeconds)
        }
        return draft.copy(steps = steps, daily = repeatCheck.isChecked)
    }

    private fun saveDraftIfValid() {
        if (!::repeatCheck.isInitialized) return
        readDraft(false)?.let { current ->
            runCatching { store.saveDraft(current, planId); draft = current }
                .onFailure { toast("草稿儲存失敗：${it.message}") }
        }
    }

    private fun validated(): Sequence? {
        val sequence = readDraft() ?: return null
        sequence.problem()?.let { toast(it); return null }
        AppCatalog.missing(this, sequence)?.let { toast("找不到 ${it.label}，請重新選擇 App。"); return null }
        draft = sequence
        store.saveDraft(sequence, planId)
        if (!Settings.canDrawOverlays(this)) {
            AlertDialog.Builder(this).setTitle("需要上層顯示權限")
                .setMessage("此權限用來顯示倒數與停止按鈕，並在排程時間切換到你指定的 App。\n\n不會讀取其他 App 的畫面內容。")
                .setPositiveButton("前往設定") { _, _ -> overlaySettings() }.setNegativeButton("稍後", null).show()
            return null
        }
        return sequence
    }

    private fun schedule() {
        val sequence = validated() ?: return
        if (!SequenceScheduler.canSchedule(this)) {
            toast("請允許「鬧鐘與提醒」，返回後再按啟用排程。")
            alarmSettings()
            return
        }
        runCatching { SequenceScheduler.save(this, sequence, planId = planId) }
            .onSuccess { toast("「${currentPlan().name}」已安排 ${formatTime(it.at)}；其他計畫不變。") }
            .onFailure { toast("排程失敗：${it.message}") }
        refreshStatus()
    }

    private fun runNow() {
        val sequence = validated() ?: return
        SequenceService.launch(this, sequence, planName = currentPlan().name)?.let { toast(it) }
    }

    private fun reloadManualDnsSession() {
        runCatching { DnsCaptureStore(this).activeManualSession() }
            .onSuccess {
                manualDnsSession = it
                manualDnsStateKnown = true
                manualDnsReadError = ""
            }.onFailure {
                manualDnsStateKnown = false
                manualDnsReadError = "暫時無法讀取手動時段；不會取消既有紀錄。請重新開啟本 App 後重試。"
            }
        refreshManualDnsStatus()
    }

    private fun refreshManualDnsStatus() {
        val session = manualDnsSession
        manualDnsStartButton.visibility = if (session == null) View.VISIBLE else View.GONE
        manualDnsFinishButton.visibility = if (session == null) View.GONE else View.VISIBLE
        manualDnsCancelButton.visibility = if (session == null) View.GONE else View.VISIBLE
        manualDnsStartButton.isEnabled = manualDnsStateKnown && session == null
        manualDnsFinishButton.isEnabled = manualDnsStateKnown && session != null
        manualDnsCancelButton.isEnabled = manualDnsStateKnown && session != null
        manualDnsStatusText.text = buildString {
            if (session == null) {
                append(if (manualDnsStateKnown) "目前沒有進行中的手動時段。" else "正在確認手動時段狀態。")
                if (manualDnsNotice.isNotBlank()) append("\n$manualDnsNotice")
            } else {
                val now = System.currentTimeMillis()
                val seconds = maxOf(0L, now - session.startedAt) / 1000
                append("手動時段進行中\n開始：${usageTime(session.startedAt)}")
                append("\n持續時間：${String.format(Locale.TAIWAN, "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)}")
                append("\n請完成操作後回來結束；此計時不代表 DNS 已全部捕獲或上傳。")
                if (now < session.startedAt) append("\n裝置時間早於開始時間，請確認系統時間。")
            }
            if (manualDnsReadError.isNotBlank()) append("\n$manualDnsReadError")
        }
    }

    private fun confirmStartManualDns() {
        if (!manualDnsStateKnown || manualDnsSession != null) return
        AlertDialog.Builder(this).setTitle("開始手動 DNS 紀錄？")
            .setMessage("此功能只保存你指定的收集時段，最後擷取全手機的 DNS 查詢與回答，不只 Exodus。請先確認 RethinkDNS VPN 與 DNS 日誌已開啟；不讀取錢包畫面、金額、地址或匯款內容，也不保證所有 DNS 都能捕獲。\n\n開始後持續到你回來按「結束紀錄並上傳」，鎖定或重啟手機不會自動結束。期間到期的啟動計畫會略過、不補跑，並暫緩 DNS 自動匯出，避免打斷操作。\n\nRethinkDNS 日誌有保留期限；請及時結束並匯出，已被清除的資料無法補回。")
            .setPositiveButton("開始並開啟 Exodus") { _, _ -> startManualDns(true) }
            .setNeutralButton("只開始") { _, _ -> startManualDns(false) }
            .setNegativeButton("取消", null).show()
    }

    private fun startManualDns(openExodus: Boolean) {
        val launch = if (openExodus) {
            runCatching { packageManager.getLaunchIntentForPackage(EXODUS_PACKAGE) }.getOrNull()
                ?: run { toast("找不到可開啟的 Exodus，尚未開始紀錄；可改選「只開始」。"); return }
        } else null
        val session = runCatching { DnsAutomation.startManual(this) }
            .onFailure { toast("無法開始手動時段：${it.message ?: it.javaClass.simpleName}") }
            .getOrNull() ?: return
        manualDnsSession = session
        manualDnsStateKnown = true
        manualDnsReadError = ""
        manualDnsNotice = ""
        lastUsageRefresh = 0L
        refreshStatus()
        if (launch == null) {
            toast("手動時段已開始。使用完畢請回到本 App，按「結束紀錄並上傳」。")
            return
        }
        val occurredAt = System.currentTimeMillis()
        val failure = runCatching {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            startActivity(launch)
        }.exceptionOrNull()
        val usageSaved = runCatching {
            UsageSync.record(this, UsageEvent(
                appName = "Exodus", packageName = EXODUS_PACKAGE, occurredAt = occurredAt,
                source = "manual", runId = session.runId,
                result = if (failure == null) "launch_requested" else "launch_failed",
                error = failure?.message.orEmpty().replace("\u0000", "").take(1000)
            ))
        }.isSuccess
        if (failure != null) {
            AlertDialog.Builder(this).setTitle("時段已開始，但無法開啟 Exodus")
                .setMessage("手動開始時間仍保留，不會因此取消。你可以自行開啟 App，完成後回來結束，或取消此時段。${if (usageSaved) "" else "\n開啟要求的使用紀錄未能儲存。"}")
                .setPositiveButton("知道了", null).show()
        } else {
            toast("已送出 Exodus 開啟要求；使用完畢請回來結束手動時段。${if (usageSaved) "" else "使用紀錄儲存失敗，但手動時段仍保留。"}")
        }
    }

    private fun confirmFinishManualDns() {
        val session = manualDnsSession ?: return
        if (!manualDnsStateKnown) return
        AlertDialog.Builder(this).setTitle("結束手動時段並安排上傳？")
            .setMessage("開始：${usageTime(session.startedAt)}\n\n按下確認時固定結束時間，不再加上 60 秒。請先完成目前 App 的操作；之後將等待匯出及上傳，可能切換至 RethinkDNS 並短暫重啟 VPN。\n\n只匯入仍保留且已被 RethinkDNS 捕獲的紀錄，不保證完整。")
            .setPositiveButton("確認結束") { _, _ ->
                runCatching { DnsAutomation.finishManual(this, session.runId) }
                    .onSuccess { window ->
                        manualDnsNotice = "已保存 ${usageTime(window.startedAt)} → ${usageTime(window.endedAt)}，待匯出／上傳；若設定關閉或發生錯誤，請到下方 DNS 設定或按重試。"
                        reloadManualDnsSession()
                        lastUsageRefresh = 0L
                        refreshStatus()
                        toast("手動時段已保存，等待匯出與上傳；請查看下方 DNS 狀態。")
                    }.onFailure { toast("結束失敗，手動時段不會由此畫面清除：${it.message ?: it.javaClass.simpleName}") }
            }.setNegativeButton("繼續紀錄", null).show()
    }

    private fun confirmCancelManualDns() {
        val session = manualDnsSession ?: return
        if (!manualDnsStateKnown) return
        AlertDialog.Builder(this).setTitle("取消這個手動時段？")
            .setMessage("取消從 ${usageTime(session.startedAt)} 開始的手動時段，不安排它的匯出／上傳。\n\n不刪除 RethinkDNS 日誌、其他 DNS 區間或已上傳的資料；之後到期的啟動計畫與自動匯出恢復正常，已略過的計畫不補跑。")
            .setPositiveButton("確認取消時段") { _, _ ->
                runCatching { DnsAutomation.cancelManual(this, session.runId) }
                    .onSuccess { cancelled ->
                        if (cancelled) {
                            manualDnsNotice = "手動時段已取消；RethinkDNS 與其他 DNS 紀錄未刪除。"
                            reloadManualDnsSession()
                            lastUsageRefresh = 0L
                            refreshStatus()
                            toast("已取消此手動時段，未刪除其他紀錄。")
                        } else {
                            toast("手動時段已變更，未取消其他時段；請確認目前狀態。")
                            reloadManualDnsSession()
                        }
                    }.onFailure { toast("取消失敗，時段仍保留：${it.message ?: it.javaClass.simpleName}") }
            }.setNegativeButton("保留時段", null).show()
    }

    private fun refreshStatus() {
        val plans = store.plans()
        val current = plans.firstOrNull { it.id == planId } ?: run {
            loadPlan(store.selectedPlan().id)
            return
        }
        val enabledPlans = plans.filter { it.schedule != null }.sortedBy { it.schedule!!.at }
        val running = SequenceService.currentStatus()
        planButton.text = "選擇計畫：${current.name}（共 ${plans.size} 個）"
        planStatusText.text = buildString {
            val schedule = current.schedule
            if (schedule == null) append("此計畫尚未啟用")
            else {
                append("此計畫下次：${formatTime(schedule.at)} · ${if (schedule.sequence.daily) "每日" else "單次"}")
                append("\n已排定：${schedule.sequence.steps.joinToString(" → ") { it.label }}")
                if (readDraft(false) != schedule.sequence) append("\n草稿與排程不同；修改尚未套用至排程。")
            }
        }
        statusText.text = buildString {
            append(running ?: "目前沒有流程執行中")
            if (enabledPlans.isEmpty()) append("\n尚未啟用任何計畫")
            else {
                append("\n已啟用 ${enabledPlans.size} 個計畫")
                enabledPlans.forEach { plan ->
                    val scheduled = checkNotNull(plan.schedule)
                    append("\n${plan.name}：${formatTime(scheduled.at)} · ${if (scheduled.sequence.daily) "每日" else "單次"}")
                }
                if (!SequenceScheduler.canSchedule(this@MainActivity)) append("\n缺少鬧鐘權限，請重新授權並啟用。")
            }
        }
        permissionText.text = "${if (Settings.canDrawOverlays(this)) "✓" else "○"} 上層顯示（必要）\n" +
            "${if (SequenceScheduler.canSchedule(this)) "✓" else "○"} 鬧鐘與提醒（定時排程必要）\n" +
            "${if (Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) "✓" else "○"} 狀態通知（建議）"
        logText.text = store.logs().take(15).joinToString("\n").ifEmpty { "執行後會記錄本啟動器送出開啟要求的時間。" }
        refreshManualDnsStatus()
        refreshUsageStatus()
    }

    private fun refreshUsageStatus() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (lastUsageRefresh != 0L && now - lastUsageRefresh < 5000) return
        lastUsageRefresh = now
        runCatching {
            val settings = UsageSyncSettings(this)
            val records = UsageLogStore(this)
            usageStatusText.text = buildString {
                append(if (settings.enabled) "自動同步已啟用" else "目前只儲存在手機，尚未啟用同步")
                append("\n待同步：${records.pendingCount()} 筆")
                if (settings.lastSuccess > 0) append("\n上次同步：${usageTime(settings.lastSuccess)}")
                if (settings.lastError.isNotBlank()) append("\n同步狀態：${settings.lastError}")
            }
            usageHistoryText.text = records.recent(5).joinToString("\n\n") { entry ->
                val event = entry.event
                val result = if (event.result == "launch_requested") "已送出開啟指令" else "開啟失敗"
                "${usageTime(event.occurredAt)}  ${event.appName}\n$result · ${if (entry.uploaded) "已同步" else "待同步"}"
            }.ifEmpty { "之後由本啟動器送出的 App 開啟要求會顯示在這裡。" }
            refreshDnsStatus()
        }.onFailure { usageStatusText.text = "暫時無法讀取使用紀錄：${it.message}" }
    }

    private fun refreshDnsStatus() {
        if (!dnsStatusLoading.compareAndSet(false, true)) return
        dnsStatusExecutor.execute {
            val text = runCatching {
                val dns = DnsSettings(this)
                val captures = DnsCaptureStore(this)
                buildString {
                append(if (dns.enabled) "DNS 自動匯出已啟用" else "DNS 自動匯出尚未啟用")
                append("\n備份助手：${if (DnsExportBridge.isEnabled(this@MainActivity)) "已連接" else "未啟用"}")
                append("\nDNS 待上傳：${captures.pendingEventCount()} 筆")
                if (!UsageSyncSettings(this@MainActivity).enabled) append("\nGoogle 自動同步尚未啟用。")
                if (dns.lastUpload > 0) append("\n上次 DNS 上傳：${usageTime(dns.lastUpload)}")
                if (dns.captureMessage.isNotEmpty()) append("\n${dns.captureMessage}")
                if (dns.uploadError.isNotEmpty()) append("\n${dns.uploadError}")
                captures.recentWindows(3).forEach { window ->
                    val state = when (window.status) {
                        "imported" -> "已匯入快照 ${window.count} 筆"
                        "error" -> "需重試匯出"
                        else -> "等待匯出"
                    }
                    append("\n${usageTime(window.startedAt)} → ${usageTime(window.endedAt)}\n$state")
                }
                }
            }.getOrDefault("暫時無法讀取 DNS 狀態；紀錄仍保留。")
            handler.post {
                dnsStatusLoading.set(false)
                if (!isDestroyed) dnsStatusText.text = text
            }
        }
    }

    private fun configureDns() {
        val enabled = DnsSettings(this).enabled
        AlertDialog.Builder(this).setTitle("DNS 自動匯出")
            .setMessage("成功完成定時或立即啟動流程後 60 秒起，或確認結束手動 DNS 時段後，助手會操作 RethinkDNS 備份與系統存檔畫面，再把指定區間的 DNS 查詢及回答上傳到你的 Google 試算表。手動時段的結束時間固定，不加 60 秒；未結束時暫緩自動匯出。\n\n手機須解鎖，匯出期間請勿切換畫面。備份會短暫重啟 VPN，可能漏記；若中斷請檢查 VPN 已恢復。完整備份只暫存本 App 私有區，不會整包上傳。關閉自動匯出不會取消已開始的手動時段。\n\n需要你在 Android 無障礙設定中親自啟用「DNS 備份助手」。")
            .setPositiveButton(if (enabled) "保持啟用" else "同意並啟用") { _, _ ->
                DnsSettings(this).setEnabled(true)
                DnsAutomation.schedule(this, true)
                lastUsageRefresh = 0L
                refreshStatus()
                if (!DnsExportBridge.isEnabled(this)) openSettings(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            .setNeutralButton("關閉自動匯出") { _, _ ->
                DnsSettings(this).setEnabled(false)
                DnsExportBridge.cancel(this, "DNS 自動匯出已關閉；請確認 RethinkDNS VPN 狀態。")
                DnsAutomation.schedule(this)
                lastUsageRefresh = 0L
                refreshStatus()
            }.setNegativeButton("取消", null).show()
    }

    private fun testDnsFlow() {
        if (!DnsSettings(this).enabled || !DnsExportBridge.isEnabled(this)) {
            toast("請先啟用 DNS 自動匯出與備份助手權限。")
            return
        }
        AlertDialog.Builder(this).setTitle("測試 DNS 自動上傳")
            .setMessage("只開啟一次 Android 系統設定，並查詢 example.com 的隨機測試子網域。60 秒後等待自動匯出與上傳，會留下真實測試紀錄。\n\n不變動原 App 順序或排程。手機請保持解鎖，匯出時請勿切換畫面。")
            .setPositiveButton("開始測試") { _, _ ->
                val now = System.currentTimeMillis()
                val next = store.nextScheduled(now - 300000L)?.at
                if (SequenceService.instance != null || DnsExportBridge.isActive() || DnsSettings(this).inbox.isNotEmpty() ||
                    next != null && next <= now + 360000) {
                    toast("目前有工作執行中或排程即將到期，請稍後再測試。")
                    return@setPositiveButton
                }
                val plan = Sequence(listOf(LaunchStep("com.android.settings", "系統設定（DNS 測試）", 1)), 0, 0)
                val failure = SequenceService.launch(this, plan)
                if (failure != null) { toast(failure); return@setPositiveButton }
                handler.postDelayed({
                    if (!dnsStatusExecutor.isShutdown) dnsStatusExecutor.execute {
                        val launched = UsageLogStore(this).recent(5).any {
                            it.event.packageName == "com.android.settings" && it.event.occurredAt >= now && it.event.result == "launch_requested"
                        }
                        if (launched && System.currentTimeMillis() < now + 50000) runCatching {
                            java.net.InetAddress.getAllByName("dns-check-${java.util.UUID.randomUUID().toString().take(8)}.example.com")
                        }
                    }
                }, 2000)
            }.setNegativeButton("取消", null).show()
    }

    private fun configureUsageSync() {
        val settings = UsageSyncSettings(this)
        val content = column().apply { setPadding(dp(20), dp(8), dp(20), 0) }
        content.addView(label("連接後，App 開啟紀錄會寫入指定試算表的「APP使用紀錄」。不會上傳其他 App 的畫面或操作內容。", 13))
        content.addView(label("Google 寫入服務網址", 13, ink, true))
        val endpoint = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
            hint = "https://script.google.com/macros/s/…/exec"
            setText(settings.endpoint)
            contentDescription = "使用紀錄寫入服務網址"
        }
        content.addView(endpoint)
        content.addView(label("連線密鑰", 13, ink, true))
        val token = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
            transformationMethod = android.text.method.PasswordTransformationMethod.getInstance()
            setText(settings.token)
            contentDescription = "使用紀錄連線密鑰"
        }
        content.addView(token)
        val enabled = CheckBox(this).apply {
            text = "自動同步使用紀錄"
            isChecked = settings.enabled || settings.endpoint.isBlank()
            setTextColor(ink)
        }
        content.addView(enabled)
        val dialog = AlertDialog.Builder(this).setTitle("連接使用紀錄試算表")
            .setView(ScrollView(this).apply { addView(content) })
            .setPositiveButton("儲存", null).setNegativeButton("取消", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val address = endpoint.text.toString().trim()
                val secret = token.text.toString().trim()
                if (enabled.isChecked && (!UsageSync.validateEndpoint(address) || secret.length < 32)) {
                    toast("請輸入有效的 Google Apps Script /exec 網址與至少 32 字元的連線密鑰。")
                    return@setOnClickListener
                }
                runCatching { settings.save(address, secret, enabled.isChecked) }
                    .onSuccess {
                        UsageSync.schedule(this, force = true)
                        DnsAutomation.schedule(this, force = true)
                        lastUsageRefresh = 0L
                        refreshStatus()
                        dialog.dismiss()
                    }.onFailure { toast("儲存失敗：${it.message}") }
            }
        }
        dialog.show()
    }

    private fun usageTime(time: Long) = SimpleDateFormat("yyyy/MM/dd HH:mm:ss", Locale.TAIWAN).format(Date(time))

    private fun overlaySettings() = openSettings(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
    private fun alarmSettings() {
        if (Build.VERSION.SDK_INT >= 31) openSettings(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$packageName")))
        else toast("此版本 Android 不需要另外授權")
    }
    private fun openSettings(intent: Intent) {
        runCatching { startActivity(intent) }.onFailure { toast("請到系統設定的「特殊應用程式存取權」開啟此權限。") }
    }
    private fun timeLabel() = String.format(Locale.TAIWAN, "%02d:%02d  選擇開始時間", draft.hour, draft.minute)
    private fun formatTime(time: Long) = SimpleDateFormat("MM/dd HH:mm", Locale.TAIWAN).format(Date(time))
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun label(value: String, size: Int, color: Int = ink, bold: Boolean = false) = TextView(this).apply {
        text = value; textSize = size.toFloat(); setTextColor(color)
        setLineSpacing(dp(3).toFloat(), 1f)
        setPadding(0, dp(4), 0, dp(4))
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }
    private fun card(parent: LinearLayout): LinearLayout = column().apply {
        setPadding(dp(16), dp(14), dp(16), dp(14))
        background = GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = dp(18).toFloat() }
        parent.addView(this, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) })
    }
    private fun button(title: String, primary: Boolean = false, action: () -> Unit): Button = Button(this).apply {
        text = title; isAllCaps = false; textSize = 15f; minHeight = dp(48)
        if (primary) { backgroundTintList = android.content.res.ColorStateList.valueOf(accent); setTextColor(Color.WHITE) }
        else setTextColor(accent)
        setOnClickListener { action() }
    }
    private fun smallButton(title: String, enabled: Boolean, action: () -> Unit) = button(title, action = action).apply {
        textSize = 12f; isEnabled = enabled; minWidth = 0; minimumWidth = 0
    }

    companion object {
        private const val EXODUS_PACKAGE = "exodusmovement.exodus"
        private const val DNS_SHEET_URL = "https://docs.google.com/spreadsheets/d/1M5SnnZIulAPbIFZAgjQeqFYX6S4NYA6-blcEpq5TlM0/edit#gid=20261129"
        private const val USAGE_SHEET_URL = "https://docs.google.com/spreadsheets/d/1M5SnnZIulAPbIFZAgjQeqFYX6S4NYA6-blcEpq5TlM0/edit#gid=20261130"
    }
}
