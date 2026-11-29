package com.tawheedxd.appsequencer

import android.app.Instrumentation
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject

object LaunchSmokeTests {
    private const val TARGET_PACKAGE = "com.android.settings"
    private const val TIMEOUT_MILLIS = 20000L

    fun run(instrumentation: Instrumentation): UsageEvent {
        val context = instrumentation.targetContext.applicationContext
        check(!context.getSystemService(KeyguardManager::class.java).isKeyguardLocked) {
            "實機啟動測試需要先由使用者解鎖手機"
        }
        check(Settings.canDrawOverlays(context)) { "實機啟動測試需要既有上層顯示權限" }
        val scheduled = SequenceStore(context).nextScheduled()
        check(scheduled == null || scheduled.at > System.currentTimeMillis() + TIMEOUT_MILLIS + 10000L) {
            "已有即將到期或過期的使用者排程，略過實機啟動測試以免干擾"
        }
        val snapshot = configurationSnapshot(context)
        val records = UsageLogStore(context)
        val existingIds = records.recent(2000).map { it.event.eventId }.toSet()
        val manager = context.packageManager
        checkNotNull(manager.getLaunchIntentForPackage(TARGET_PACKAGE)) { "找不到系統設定的啟動入口" }
        val label = manager.getApplicationLabel(manager.getApplicationInfo(TARGET_PACKAGE, 0)).toString()
        val sequence = Sequence(listOf(LaunchStep(TARGET_PACKAGE, label, 1)), 0, 0)
        var startedAt = 0L
        try {
            instrumentation.startActivitySync(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            instrumentation.waitForIdleSync()
            var launchResult: Result<Unit>? = null
            instrumentation.runOnMainSync {
                launchResult = runCatching {
                    check(SequenceService.instance == null) { "已有流程執行中，不能進行實機啟動測試" }
                    check(configurationSnapshot(context) == snapshot) { "使用者草稿或排程已變更，取消實機啟動測試" }
                    check(!context.getSystemService(KeyguardManager::class.java).isKeyguardLocked) {
                        "手機已鎖定，取消實機啟動測試"
                    }
                    check(Settings.canDrawOverlays(context)) { "上層顯示權限已關閉，取消實機啟動測試" }
                    startedAt = System.currentTimeMillis()
                    val failure = SequenceService.launch(context, sequence)
                    check(failure == null) { "實機啟動流程未開始：$failure" }
                }
            }
            checkNotNull(launchResult).getOrThrow()
            val deadline = SystemClock.elapsedRealtime() + TIMEOUT_MILLIS
            while (SystemClock.elapsedRealtime() < deadline) {
                val matches = records.recent(2000).map { it.event }.filter { event ->
                    event.eventId !in existingIds && event.packageName == TARGET_PACKAGE && event.occurredAt >= startedAt
                }
                if (matches.isNotEmpty()) {
                    check(matches.size == 1) { "單步實機測試產生多筆設定 App 紀錄" }
                    val event = matches.single()
                    check(event.source == "manual" && event.scheduledAt == null) { "實機測試來源不符手動啟動" }
                    check(event.appName == label.take(128) && event.packageName == TARGET_PACKAGE) { "實機測試目標 App 不符" }
                    check(event.stepIndex == 1 && event.stepCount == 1) { "實機測試並非單步流程" }
                    check(event.result == "launch_requested" && event.error.isEmpty()) { "系統設定啟動要求失敗：${event.error}" }
                    check(event.occurredAt in startedAt..System.currentTimeMillis()) { "實機紀錄時間不在測試期間" }
                    check(event.device == Build.MODEL && event.runId.isNotBlank()) { "實機紀錄裝置或執行 ID 不完整" }
                    var finished = false
                    instrumentation.runOnMainSync { finished = SequenceService.instance == null }
                    if (finished) return event
                }
                SystemClock.sleep(100)
            }
            error("逾時：正式資料庫未出現完整單步啟動紀錄，或流程尚未結束；請檢查執行紀錄")
        } finally {
            check(configurationSnapshot(context) == snapshot) { "實機測試期間使用者草稿或排程發生變更" }
        }
    }

    private fun configurationSnapshot(context: Context): String {
        val store = SequenceStore(context)
        return JSONObject().apply {
            put("selectedPlanId", store.selectedPlan().id)
            put("plans", JSONArray().apply {
                store.plans().forEach { plan -> put(JSONObject().apply {
                    put("id", plan.id)
                    put("name", plan.name)
                    put("draft", JSONObject(plan.draft.encode()))
                    put("schedule", plan.schedule?.let { schedule -> JSONObject().apply {
                        put("sequence", JSONObject(schedule.sequence.encode()))
                        put("at", schedule.at)
                        put("token", schedule.token)
                    } } ?: JSONObject.NULL)
                }) }
            })
        }.toString()
    }
}
