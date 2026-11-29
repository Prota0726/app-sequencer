package com.tawheedxd.appsequencer

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.Network
import android.os.Build
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.URI
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection

class UsageSyncSettings(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("usage_sync", Context.MODE_PRIVATE)
    val endpoint: String get() = preferences.getString("endpoint", "").orEmpty()
    val token: String get() = preferences.getString("token", "").orEmpty()
    val enabled: Boolean get() = preferences.getBoolean("enabled", false)
    val lastSuccess: Long get() = preferences.getLong("last_success", 0)
    val lastError: String get() = preferences.getString("last_error", "").orEmpty()

    fun save(endpoint: String, token: String, enabled: Boolean) {
        val normalizedEndpoint = endpoint.trim()
        val normalizedToken = token.trim()
        require(normalizedEndpoint.isEmpty() && !enabled || UsageSync.validateEndpoint(normalizedEndpoint)) {
            "請使用 Google Apps Script 的 HTTPS /exec 部署網址"
        }
        require(!enabled || normalizedToken.length >= 32) { "同步密鑰至少需要 32 個字元" }
        require(normalizedToken.length <= 256) { "同步密鑰不可超過 256 個字元" }
        val changed = this.endpoint != normalizedEndpoint || this.token != normalizedToken
        check(preferences.edit().apply {
            putString("endpoint", normalizedEndpoint)
            putString("token", normalizedToken)
            putBoolean("enabled", enabled)
            if (changed) { putLong("last_success", 0); putString("last_error", "") }
        }.commit()) { "無法儲存同步設定" }
    }

    internal fun markSuccess() {
        preferences.edit().putLong("last_success", System.currentTimeMillis()).putString("last_error", "").apply()
    }

    internal fun markError(message: String) {
        preferences.edit().putString("last_error", message.take(300)).apply()
    }
}

object UsageSync {
    const val SPREADSHEET_ID = "1M5SnnZIulAPbIFZAgjQeqFYX6S4NYA6-blcEpq5TlM0"
    const val SHEET_NAME = "APP使用紀錄"
    private const val JOB_ID = 62001

    fun record(context: Context, event: UsageEvent) {
        try { UsageLogStore(context).record(event) }
        catch (failure: Exception) {
            runCatching { SequenceStore(context).log("無法儲存 App 使用紀錄：${failure.javaClass.simpleName}") }
            return
        }
        schedule(context)
    }

    fun schedule(context: Context, force: Boolean = false) {
        try {
            val settings = UsageSyncSettings(context)
            val scheduler = context.getSystemService(JobScheduler::class.java)
            if (!settings.enabled) { scheduler.cancel(JOB_ID); return }
            if (!validateEndpoint(settings.endpoint) || settings.token.isBlank()) {
                settings.markError("請完成 Google 試算表同步設定")
                return
            }
            if (UsageLogStore(context).pendingCount() == 0) return
            if (!force && scheduler.getPendingJob(JOB_ID) != null) return
            val job = JobInfo.Builder(JOB_ID, ComponentName(context, UsageSyncJobService::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .setBackoffCriteria(30000, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .build()
            check(scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS) { "系統未接受同步工作" }
        } catch (failure: Exception) {
            runCatching { UsageSyncSettings(context).markError("無法安排同步：${failure.javaClass.simpleName}") }
            runCatching { SequenceStore(context).log("App 使用紀錄已保留，稍後重試同步。") }
        }
    }

    fun validateEndpoint(url: String): Boolean = runCatching {
        val address = URI(url)
        address.scheme.equals("https", true) && address.host.equals("script.google.com", true) &&
            address.userInfo == null && address.port in setOf(-1, 443) && address.rawQuery == null &&
            address.rawFragment == null && address.rawPath.matches(Regex("/macros/s/[A-Za-z0-9_-]+/exec"))
    }.getOrDefault(false)
}

internal object UsageUploadProtocol {
    const val MAX_REQUEST_BYTES = 128 * 1024

    fun request(token: String, events: List<UsageEvent>): ByteArray = JSONObject().apply {
        put("token", token)
        put("spreadsheetId", UsageSync.SPREADSHEET_ID)
        put("events", JSONArray().apply { events.forEach { put(it.toJson()) } })
    }.toString().toByteArray(Charsets.UTF_8)

    fun batch(token: String, events: List<UsageEvent>): UsageUploadBatch {
        require(events.isNotEmpty())
        var count = events.size
        var selected = events
        var payload = request(token, selected)
        while (payload.size > MAX_REQUEST_BYTES && count > 1) {
            count = maxOf(1, count / 2)
            selected = events.take(count)
            payload = request(token, selected)
        }
        if (payload.size > MAX_REQUEST_BYTES) throw UsageUploadException("單筆紀錄或密鑰超過同步大小限制，紀錄仍保留", false)
        return UsageUploadBatch(selected, payload)
    }

    fun accepted(response: String, events: List<UsageEvent>): List<String> {
        val json = try { JSONObject(response) }
        catch (failure: Exception) { throw IOException("同步伺服器未回傳有效 JSON", failure) }
        if (json.opt("ok") != true) {
            val code = json.optString("error").takeIf { it.matches(Regex("[A-Za-z0-9_]{1,80}")) }
            val detail = if (code == null) "" else "（$code）"
            throw UsageUploadException("同步伺服器拒絕紀錄$detail；請確認部署及密鑰", json.opt("retryable") != false)
        }
        if (json.optString("spreadsheetId") != UsageSync.SPREADSHEET_ID || json.optString("sheetName") != UsageSync.SHEET_NAME) {
            throw IOException("同步伺服器回覆的試算表或分頁不符")
        }
        val accepted = json.optJSONArray("acceptedEventIds") ?: throw IOException("同步伺服器缺少紀錄確認清單")
        val sent = events.map { it.eventId }.toSet()
        val ids = List(accepted.length()) { index ->
            accepted.opt(index) as? String ?: throw IOException("同步伺服器回覆的紀錄識別碼無效")
        }
        if (ids.distinct().size != ids.size || ids.any { it !in sent }) throw IOException("同步伺服器確認了本批次以外的紀錄")
        return ids
    }

    fun redirect(from: URL, status: Int, location: String?): URL {
        if (status !in setOf(302, 303) || !UsageSync.validateEndpoint(from.toString()) || location == null) {
            throw IOException("同步伺服器使用不支援的重新導向")
        }
        val target = try { URI(location) }
        catch (failure: Exception) { throw IOException("同步伺服器重新導向網址無效", failure) }
        if (!target.scheme.equals("https", true) || !target.host.equals("script.googleusercontent.com", true) ||
            target.userInfo != null || target.port !in setOf(-1, 443) || target.rawFragment != null ||
            target.rawPath != "/macros/echo" || target.rawQuery.isNullOrEmpty()) {
            throw IOException("已拒絕非 Google Apps Script 回覆網址的重新導向")
        }
        return target.toURL()
    }
}

internal class UsageUploadException(message: String, val retryable: Boolean) : IOException(message)
internal data class UsageUploadBatch(val events: List<UsageEvent>, val payload: ByteArray)

class UsageSyncJobService : JobService() {
    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var currentTask: UploadTask? = null

    override fun onStartJob(parameters: JobParameters): Boolean {
        currentTask?.cancel()
        val task = UploadTask(parameters)
        currentTask = task
        executor.execute {
            val result = synchronize(task)
            mainHandler.post {
                if (currentTask === task && !task.cancelled.get()) {
                    currentTask = null
                    jobFinished(parameters, result.retry)
                    if (!result.retry && result.checkForNewEvents) UsageSync.schedule(this, true)
                }
            }
        }
        return true
    }

    override fun onStopJob(parameters: JobParameters): Boolean {
        currentTask?.takeIf { it.parameters.jobId == parameters.jobId }?.let { task ->
            currentTask = null
            task.cancel()
        }
        return runCatching { UsageSyncSettings(this).enabled && UsageLogStore(this).pendingCount() > 0 }.getOrDefault(true)
    }

    override fun onDestroy() {
        currentTask?.cancel()
        currentTask = null
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun synchronize(task: UploadTask): SyncResult {
        val settings = UsageSyncSettings(this)
        val store = UsageLogStore(this)
        return try {
            repeat(5) {
                task.checkActive()
                if (!settings.enabled) return SyncResult(false)
                val pending = store.pending()
                if (pending.isEmpty()) return SyncResult(false)
                if (!UsageSync.validateEndpoint(settings.endpoint) || settings.token.isBlank()) {
                    throw IOException("請完成 Google 試算表同步設定")
                }
                val batch = UsageUploadProtocol.batch(settings.token, pending)
                val events = batch.events
                val response = upload(task, settings.endpoint, batch.payload)
                val accepted = UsageUploadProtocol.accepted(response, events)
                task.checkActive()
                if (accepted.isEmpty()) throw IOException("伺服器尚未確認這批紀錄，稍後重試")
                store.acknowledge(accepted)
                settings.markSuccess()
                if (accepted.size < events.size) throw IOException("部分紀錄尚未確認，稍後重試")
            }
            SyncResult(store.pendingCount() > 0)
        } catch (failure: Exception) {
            if (!task.cancelled.get()) runCatching {
                settings.markError(failure.message ?: "同步暫時失敗，稍後重試")
            }
            if (failure is UsageUploadException && !failure.retryable) SyncResult(false, false)
            else SyncResult(runCatching { settings.enabled && store.pendingCount() > 0 }.getOrDefault(true))
        }
    }

    private fun upload(task: UploadTask, endpoint: String, payload: ByteArray): String {
        val initial = URL(endpoint)
        val response = exchange(task, initial, payload)
        return if (response.status in 200..299) response.body else {
            val redirected = UsageUploadProtocol.redirect(initial, response.status, response.location)
            val final = exchange(task, redirected, null)
            if (final.status !in 200..299) throw IOException("同步伺服器回覆 HTTP ${final.status}")
            final.body
        }
    }

    private fun exchange(task: UploadTask, address: URL, payload: ByteArray?): Response {
        task.checkActive()
        val network: Network? = if (Build.VERSION.SDK_INT >= 28) task.parameters.network else null
        val connection = (network?.openConnection(address) ?: address.openConnection()) as HttpsURLConnection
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
            if (status in 200..299) {
                val body = connection.inputStream.use { stream ->
                    val output = ByteArrayOutputStream()
                    val buffer = ByteArray(4096)
                    while (true) {
                        task.checkActive()
                        val count = stream.read(buffer)
                        if (count < 0) break
                        if (output.size() + count > 262144) throw IOException("同步伺服器回覆過大")
                        output.write(buffer, 0, count)
                    }
                    output.toString(Charsets.UTF_8.name())
                }
                return Response(status, body, null)
            }
            if (status !in setOf(302, 303)) throw IOException("同步伺服器回覆 HTTP $status")
            return Response(status, "", connection.getHeaderField("Location"))
        } finally {
            task.connection = null
            connection.disconnect()
        }
    }

    private data class Response(val status: Int, val body: String, val location: String?)
    private data class SyncResult(val retry: Boolean, val checkForNewEvents: Boolean = true)

    private class UploadTask(val parameters: JobParameters) {
        val cancelled = AtomicBoolean(false)
        @Volatile var connection: HttpsURLConnection? = null

        fun checkActive() {
            if (cancelled.get() || Thread.currentThread().isInterrupted) throw InterruptedIOException("同步已中斷，紀錄仍保留")
        }

        fun cancel() {
            cancelled.set(true)
            connection?.disconnect()
        }
    }
}
