package com.tawheedxd.appsequencer

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection

object DnsUpload {
    private const val JOB_ID = 62004

    fun schedule(context: Context, force: Boolean = false) {
        val settings = DnsSettings(context)
        val connection = UsageSyncSettings(context)
        val scheduler = context.getSystemService(JobScheduler::class.java)
        if (!settings.enabled || !connection.enabled) { scheduler.cancel(JOB_ID); return }
        if (settings.uploadBlocked && !force || DnsCaptureStore(context).pendingEventCount() == 0) return
        if (!UsageSync.validateEndpoint(connection.endpoint) || connection.token.isBlank()) {
            settings.uploadStatus("請先完成 Google 試算表連接設定。", true)
            return
        }
        if (!force && scheduler.getPendingJob(JOB_ID) != null) return
        check(scheduler.schedule(JobInfo.Builder(JOB_ID, ComponentName(context, DnsUploadJobService::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPersisted(true)
            .setBackoffCriteria(60000, JobInfo.BACKOFF_POLICY_EXPONENTIAL).build()) == JobScheduler.RESULT_SUCCESS)
    }
}

internal object DnsUploadProtocol {
    fun batch(token: String, events: List<DnsEvent>): Pair<List<DnsEvent>, ByteArray> {
        require(events.isNotEmpty())
        var selected = events.take(50)
        while (true) {
            val payload = JSONObject().apply {
                put("kind", "dns")
                put("token", token)
                put("spreadsheetId", UsageSync.SPREADSHEET_ID)
                put("events", JSONArray().apply { selected.forEach { put(it.toJson()) } })
            }.toString().toByteArray(Charsets.UTF_8)
            if (payload.size <= UsageUploadProtocol.MAX_REQUEST_BYTES) return selected to payload
            if (selected.size == 1) throw UsageUploadException("單筆 DNS 紀錄過大；仍保留在手機，未截斷資料。", false)
            selected = selected.take(maxOf(1, selected.size / 2))
        }
    }

    fun accepted(response: String, events: List<DnsEvent>): List<String> {
        val json = try { JSONObject(response) } catch (failure: Exception) {
            throw IOException("Google 服務未回傳 JSON，請確認部署權限。", failure)
        }
        if (json.opt("ok") != true) {
            val code = json.optString("error").takeIf { it.matches(Regex("[A-Za-z0-9_]{1,80}")) }.orEmpty()
            throw UsageUploadException("DNS 上傳被拒絕（$code）；請更新 Google 接收程式並確認密鑰。", json.opt("retryable") != false)
        }
        if (json.optString("spreadsheetId") != UsageSync.SPREADSHEET_ID || json.optString("sheetName") != "DNS紀錄") {
            throw UsageUploadException("Google 服務尚未支援 DNS 或目的分頁不符；請部署新版接收程式。", false)
        }
        val values = json.optJSONArray("acceptedEventIds") ?: throw IOException("缺少 DNS 上傳確認清單")
        val sent = events.map { it.eventId }.toSet()
        val accepted = List(values.length()) { values.opt(it) as? String ?: throw IOException("DNS 確認識別碼無效") }
        if (accepted.distinct().size != accepted.size || accepted.any { it !in sent }) throw IOException("DNS 確認清單包含非本批次紀錄")
        return accepted
    }
}

class DnsUploadJobService : JobService() {
    private val executor = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var currentTask: Task? = null

    override fun onStartJob(parameters: JobParameters): Boolean {
        currentTask?.cancel()
        val task = Task(parameters)
        currentTask = task
        executor.execute {
            val result = synchronize(task)
            handler.post {
                if (currentTask === task && !task.cancelled.get()) {
                    currentTask = null
                    jobFinished(parameters, result)
                    if (!result && !DnsSettings(this).uploadBlocked) DnsAutomation.rescheduleUpload(this)
                }
            }
        }
        return true
    }

    override fun onStopJob(parameters: JobParameters): Boolean {
        currentTask?.cancel()
        currentTask = null
        return DnsSettings(this).enabled && UsageSyncSettings(this).enabled
    }

    override fun onDestroy() {
        currentTask?.cancel()
        currentTask = null
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun synchronize(task: Task): Boolean {
        val settings = DnsSettings(this)
        val connection = UsageSyncSettings(this)
        val store = DnsCaptureStore(this)
        return try {
            repeat(5) {
                task.checkActive()
                if (!settings.enabled || !connection.enabled || settings.uploadBlocked) return false
                val pending = store.pendingEvents()
                if (pending.isEmpty()) return false
                if (!UsageSync.validateEndpoint(connection.endpoint) || connection.token.isBlank()) {
                    throw UsageUploadException("請完成 Google 試算表連接設定。", false)
                }
                val identities = DnsAppIdentityResolver(this)
                val resolved = pending.map { event -> event.copy(data = identities.resolve(event.data)) }
                val (events, payload) = DnsUploadProtocol.batch(connection.token, resolved)
                val initial = URL(connection.endpoint)
                val first = exchange(task, initial, payload)
                val response = if (first.status in 200..299) first else {
                    exchange(task, UsageUploadProtocol.redirect(initial, first.status, first.location), null)
                }
                if (response.status !in 200..299) throw IOException("Google 服務回覆 HTTP ${response.status}")
                val accepted = DnsUploadProtocol.accepted(response.body, events)
                task.checkActive()
                if (accepted.isEmpty()) throw IOException("Google 尚未確認 DNS 紀錄，稍後重試。")
                store.acknowledge(accepted)
                settings.uploadStatus("", success = true)
                if (accepted.size < events.size) throw IOException("部分 DNS 紀錄尚未確認，稍後重試。")
            }
            store.pendingEventCount() > 0
        } catch (failure: Exception) {
            val permanent = failure is UsageUploadException && !failure.retryable
            if (!task.cancelled.get()) settings.uploadStatus(failure.message ?: "DNS 上傳暫時失敗。", permanent)
            !permanent && settings.enabled && connection.enabled && store.pendingEventCount() > 0
        }
    }

    private fun exchange(task: Task, url: URL, payload: ByteArray?): Response {
        task.checkActive()
        val network = if (Build.VERSION.SDK_INT >= 28) task.parameters.network else null
        val connection = (network?.openConnection(url) ?: url.openConnection()) as HttpsURLConnection
        task.connection = connection
        try {
            task.checkActive()
            connection.connectTimeout = 8000
            connection.readTimeout = 10000
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.requestMethod = if (payload == null) "GET" else "POST"
            connection.setRequestProperty("Accept", "application/json")
            if (payload != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.setFixedLengthStreamingMode(payload.size)
                connection.outputStream.use { it.write(payload) }
            }
            val status = connection.responseCode
            task.checkActive()
            if (status in setOf(302, 303)) return Response(status, "", connection.getHeaderField("Location"))
            if (status !in 200..299) throw IOException("Google 服務回覆 HTTP $status")
            val body = connection.inputStream.use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                while (true) {
                    task.checkActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (output.size() + count > 262144) throw IOException("Google 服務回覆過大")
                    output.write(buffer, 0, count)
                }
                output.toString(Charsets.UTF_8.name())
            }
            return Response(status, body, null)
        } finally {
            task.connection = null
            connection.disconnect()
        }
    }

    private data class Response(val status: Int, val body: String, val location: String?)

    private class Task(val parameters: JobParameters) {
        val cancelled = AtomicBoolean(false)
        @Volatile var connection: HttpsURLConnection? = null
        fun cancel() { cancelled.set(true); connection?.disconnect() }
        fun checkActive() {
            if (cancelled.get() || Thread.currentThread().isInterrupted) throw InterruptedIOException("DNS 同步已中斷，紀錄仍保留。")
        }
    }
}
