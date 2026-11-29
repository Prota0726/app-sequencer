package com.tawheedxd.appsequencer

import android.app.KeyguardManager
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class DnsSettings(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("dns_automation", Context.MODE_PRIVATE)
    val enabled: Boolean get() = preferences.getBoolean("enabled", false)
    val captureBlocked: Boolean get() = preferences.getBoolean("capture_blocked", false)
    val captureMessage: String get() = preferences.getString("capture_message", "").orEmpty()
    val uploadError: String get() = preferences.getString("upload_error", "").orEmpty()
    val uploadBlocked: Boolean get() = preferences.getBoolean("upload_blocked", false)
    val lastUpload: Long get() = preferences.getLong("last_upload", 0)
    internal val inbox: String get() = preferences.getString("inbox", "").orEmpty()

    fun setEnabled(enabled: Boolean) {
        check(preferences.edit().putBoolean("enabled", enabled).commit()) { "無法儲存 DNS 設定" }
    }

    internal fun captureStatus(message: String, blocked: Boolean = false) {
        preferences.edit().putString("capture_message", message.take(300)).putBoolean("capture_blocked", blocked).commit()
    }

    internal fun uploadStatus(error: String, blocked: Boolean = false, success: Boolean = false) {
        preferences.edit().putString("upload_error", error.take(300)).putBoolean("upload_blocked", blocked).apply {
            if (success) putLong("last_upload", System.currentTimeMillis())
        }.commit()
    }

    internal fun saveInbox(value: String) {
        check(preferences.edit().putString("inbox", value).commit()) { "無法儲存 DNS 匯入工作" }
    }
}

object DnsAutomation {
    const val TAIL_MILLIS = 60000L
    private const val CAPTURE_JOB = 62002
    private const val IMPORT_JOB = 62003
    private val executor = Executors.newSingleThreadExecutor()
    private val initialized = AtomicBoolean(false)

    fun startManual(context: Context): ManualDnsSession = synchronized(DnsExportBridge.lock) {
        val settings = DnsSettings(context)
        val connection = UsageSyncSettings(context)
        check(settings.enabled) { "請先啟用 DNS 自動匯出。" }
        check(connection.enabled && UsageSync.validateEndpoint(connection.endpoint) && connection.token.length in 32..256) {
            "請先連接 Google 試算表並啟用同步。"
        }
        check(!settings.captureBlocked && !settings.uploadBlocked) { "請先確認 DNS 錯誤原因，並重試匯出／上傳。" }
        check(DnsExportBridge.isEnabled(context)) { "請先啟用「DNS 備份助手」權限。" }
        check(!context.getSystemService(KeyguardManager::class.java).isKeyguardLocked) { "請先解鎖手機。" }
        check(!DnsExportBridge.isActive() && settings.inbox.isEmpty()) { "DNS 匯出或匯入中，請完成後再開始。" }
        check(SequenceService.instance == null) { "請先停止目前的 App 啟動流程。" }
        check(context.packageManager.getLaunchIntentForPackage(DnsExportBridge.RETHINK_PACKAGE) != null) {
            "找不到 RethinkDNS，請先完成安裝與設定。"
        }
        val session = DnsCaptureStore(context).startManualSession()
        runCatching { context.getSystemService(JobScheduler::class.java).cancel(CAPTURE_JOB) }
        runCatching { settings.captureStatus("手動時段進行中；暫緩自動匯出，請返回本 App 結束並上傳。") }
        runCatching { SequenceStore(context).log("已開始手動 DNS 時段；請確認 RethinkDNS VPN 與日誌持續開啟。") }
        session
    }

    fun finishManual(context: Context, runId: String): DnsWindow {
        val window = synchronized(DnsExportBridge.lock) {
            val captures = DnsCaptureStore(context)
            val completed = captures.finishManualSession(runId)
            runCatching {
                val settings = DnsSettings(context)
                if (!settings.captureBlocked && captures.activeManualSession() == null) {
                    settings.captureStatus("手動 DNS 時段已保存，等待匯出與上傳。")
                }
            }
            completed
        }
        runCatching { SequenceStore(context).log("手動 DNS 時段已結束並保存，等待匯出與上傳。") }
        schedule(context)
        return window
    }

    fun cancelManual(context: Context, runId: String): Boolean {
        val cancelled = synchronized(DnsExportBridge.lock) {
            val removed = DnsCaptureStore(context).cancelManualSession(runId)
            runCatching {
                val settings = DnsSettings(context)
                if (removed && !settings.captureBlocked) {
                    settings.captureStatus("手動 DNS 時段已取消；其他待處理的 DNS 區間不變。")
                }
            }
            removed
        }
        if (cancelled) {
            runCatching { SequenceStore(context).log("已取消手動 DNS 時段，未建立新上傳區間；其他紀錄不變。") }
            schedule(context)
        }
        return cancelled
    }

    fun completed(context: Context, runId: String, firstLaunchAt: Long, lastLaunchAt: Long) {
        if (!DnsSettings(context).enabled) return
        require(firstLaunchAt > 0 && lastLaunchAt >= firstLaunchAt)
        val application = context.applicationContext
        executor.execute {
            runCatching {
                DnsCaptureStore(application).addWindow(runId, firstLaunchAt, lastLaunchAt + TAIL_MILLIS)
                SequenceStore(application).log("DNS 區間已保留；最後開啟要求後 60 秒起，待手機解鎖自動匯出。")
                scheduleNow(application, false)
            }.onFailure { DnsSettings(application).captureStatus("無法保存 DNS 區間：${it.javaClass.simpleName}", true) }
        }
    }

    fun schedule(context: Context, force: Boolean = false) {
        val application = context.applicationContext
        executor.execute { scheduleNow(application, force) }
    }

    internal fun rescheduleUpload(context: Context) {
        val application = context.applicationContext
        executor.execute { runCatching { DnsUpload.schedule(application, true) } }
    }

    private fun scheduleNow(context: Context, force: Boolean) {
        runCatching {
            if (initialized.compareAndSet(false, true)) RethinkDnsImporter.cleanupStale(context)
            val settings = DnsSettings(context)
            val scheduler = context.getSystemService(JobScheduler::class.java)
            if (settings.inbox.isNotEmpty()) scheduleImport(context)
            if (!settings.enabled) {
                scheduler.cancel(CAPTURE_JOB)
                DnsUpload.schedule(context)
                return
            }
            if (force) {
                settings.captureStatus("已要求重試匯出")
                settings.uploadStatus("")
            }
            if (settings.inbox.isNotEmpty()) {
                scheduleImport(context)
                return
            }
            DnsUpload.schedule(context, force)
            if (settings.captureBlocked || DnsExportBridge.isActive()) return
            if (DnsCaptureStore(context).activeManualSession() != null) {
                scheduler.cancel(CAPTURE_JOB)
                settings.captureStatus("手動時段進行中；暫緩自動匯出，請返回本 App 結束並上傳。")
                return
            }
            if (!DnsExportBridge.isEnabled(context)) {
                settings.captureStatus("請啟用「DNS 備份助手」無障礙服務；尚未匯出。")
                return
            }
            val next = DnsCaptureStore(context).nextWindowTime() ?: return
            if (!force && scheduler.getPendingJob(CAPTURE_JOB) != null) return
            check(scheduler.schedule(JobInfo.Builder(CAPTURE_JOB, ComponentName(context, DnsCaptureJobService::class.java))
                .setMinimumLatency(maxOf(0L, next - System.currentTimeMillis()))
                .setPersisted(true)
                .setBackoffCriteria(60000, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .build()) == JobScheduler.RESULT_SUCCESS)
        }.onFailure {
            DnsSettings(context).captureStatus("無法安排 DNS 工作：${it.javaClass.simpleName}", true)
        }
    }

    internal fun beginExport(context: Context): Boolean {
        synchronized(DnsExportBridge.lock) { return beginExportLocked(context) }
    }

    private fun beginExportLocked(context: Context): Boolean {
        val settings = DnsSettings(context)
        if (!settings.enabled || settings.captureBlocked || DnsExportBridge.isActive()) return false
        if (DnsCaptureStore(context).activeManualSession() != null) {
            settings.captureStatus("手動時段進行中；暫緩自動匯出，請返回本 App 結束並上傳。")
            return false
        }
        if (settings.inbox.isNotEmpty()) { scheduleImport(context); return false }
        val windows = DnsCaptureStore(context).pendingWindows(System.currentTimeMillis())
        if (windows.isEmpty()) { schedule(context); return false }
        val now = System.currentTimeMillis()
        val nextSequence = SequenceStore(context).nextScheduled(now - 300000L)?.at
        if (SequenceService.instance != null ||
            nextSequence != null && nextSequence <= now + 150000L ||
            context.getSystemService(KeyguardManager::class.java).isKeyguardLocked) {
            settings.captureStatus("等待手機解鎖且沒有啟動流程；原 DNS 時間區間不變。")
            return true
        }
        if (!DnsExportBridge.isEnabled(context)) {
            settings.captureStatus("請啟用「DNS 備份助手」無障礙服務；尚未匯出。")
            return false
        }
        settings.captureStatus("正在開啟 RethinkDNS 匯出；請暫時不要切換畫面。")
        if (!DnsExportBridge.start(context, windows.map { it.runId })) {
            settings.captureStatus("無法啟動 DNS 匯出，請確認 RethinkDNS 與無障礙權限後重試。", true)
        }
        return false
    }

    fun onBackupReady(context: Context, file: File, runIds: List<String>) {
        val application = context.applicationContext
        runCatching {
            check(file.canonicalPath.startsWith(application.filesDir.canonicalPath + File.separator))
            DnsSettings(application).saveInbox(JSONObject().apply {
                put("file", file.canonicalPath)
                put("runIds", JSONArray(runIds))
            }.toString())
            DnsSettings(application).captureStatus("備份已接收，正在擷取指定區間的 DNS 資料。")
            scheduleImport(application)
        }.onFailure {
            file.delete()
            onExportFailed(application, runIds, "無法安排 DNS 匯入：${it.javaClass.simpleName}")
        }
    }

    fun onExportFailed(context: Context, runIds: List<String>, message: String) {
        val safeMessage = message.take(300)
        DnsSettings(context).captureStatus(safeMessage, true)
        val application = context.applicationContext
        executor.execute { runCatching { runIds.forEach { DnsCaptureStore(application).markError(it, safeMessage) } } }
        SequenceStore(context).log("DNS 匯出未完成；請查看 DNS 狀態，並確認 RethinkDNS VPN 仍在執行。")
    }

    private fun scheduleImport(context: Context) {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        if (scheduler.getPendingJob(IMPORT_JOB) != null) return
        check(scheduler.schedule(JobInfo.Builder(IMPORT_JOB, ComponentName(context, DnsImportJobService::class.java))
            .setMinimumLatency(0).setPersisted(true).build()) == JobScheduler.RESULT_SUCCESS)
    }

    internal fun importPending(context: Context) {
        val settings = DnsSettings(context)
        if (settings.inbox.isEmpty()) return
        var file: File? = null
        var runIds = emptyList<String>()
        try {
            val inbox = JSONObject(settings.inbox)
            val archive = File(inbox.getString("file"))
            check(archive.canonicalPath.startsWith(context.filesDir.canonicalPath + File.separator))
            file = archive
            val ids = inbox.getJSONArray("runIds")
            runIds = List(ids.length()) { ids.getString(it) }
            check(settings.enabled) { "DNS 自動匯出已關閉；未匯入備份。" }
            val store = DnsCaptureStore(context)
            val windows = runIds.mapNotNull { store.window(it) }.filter { it.status != "imported" }
            if (windows.isEmpty()) {
                settings.captureStatus("既有 DNS 快照已匯入，正在清除備份暫存。")
                return
            }
            val count = RethinkDnsImporter.importBackup(context, archive, windows, store)
            settings.captureStatus("已匯入 DNS 快照：$count 筆；僅包含原指定區間。")
        } catch (failure: Exception) {
            onExportFailed(context, runIds, "DNS 匯入失敗：${failure.javaClass.simpleName}；請重試匯出。")
        } finally {
            file?.delete()
            settings.saveInbox("")
        }
    }
}

class DnsCaptureJobService : JobService() {
    private val executor = Executors.newSingleThreadExecutor()
    private val stopped = AtomicBoolean(false)
    override fun onStartJob(parameters: JobParameters): Boolean {
        stopped.set(false)
        executor.execute {
            val retry = runCatching {
                if (stopped.get()) false else DnsAutomation.beginExport(this)
            }.getOrElse {
                DnsSettings(this).captureStatus("DNS 匯出無法啟動：${it.javaClass.simpleName}", true)
                false
            }
            Handler(Looper.getMainLooper()).post { if (!stopped.get()) jobFinished(parameters, retry) }
        }
        return true
    }

    override fun onStopJob(parameters: JobParameters): Boolean {
        stopped.set(true)
        return DnsSettings(this).enabled && !DnsExportBridge.isActive()
    }
    override fun onDestroy() { stopped.set(true); executor.shutdownNow(); super.onDestroy() }
}

class DnsImportJobService : JobService() {
    private val executor = Executors.newSingleThreadExecutor()
    private val stopped = AtomicBoolean(false)

    override fun onStartJob(parameters: JobParameters): Boolean {
        stopped.set(false)
        executor.execute {
            DnsAutomation.importPending(this)
            Handler(Looper.getMainLooper()).post {
                if (!stopped.get()) {
                    jobFinished(parameters, false)
                    DnsAutomation.schedule(this)
                }
            }
        }
        return true
    }

    override fun onStopJob(parameters: JobParameters): Boolean { stopped.set(true); return true }
    override fun onDestroy() { stopped.set(true); executor.shutdown(); super.onDestroy() }
}
