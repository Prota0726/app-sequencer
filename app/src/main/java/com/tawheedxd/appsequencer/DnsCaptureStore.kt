package com.tawheedxd.appsequencer

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID

data class DnsWindow(
    val runId: String,
    val startedAt: Long,
    val endedAt: Long,
    val status: String = "waiting",
    val message: String = "",
    val count: Int = 0
) {
    init {
        require(isDnsRunId(runId)) { "DNS 執行識別碼無效" }
        require(startedAt in DNS_MIN_TIME until DNS_MAX_TIME && endedAt in DNS_MIN_TIME until DNS_MAX_TIME &&
            startedAt < endedAt) { "DNS 收集區間無效" }
        require(status in setOf("waiting", "imported", "error") && count >= 0) { "DNS 收集狀態無效" }
    }
}

data class ManualDnsSession(val runId: String, val startedAt: Long) {
    init {
        require(isDnsRunId(runId)) { "DNS 執行識別碼無效" }
        require(startedAt in DNS_MIN_TIME until DNS_MAX_TIME) { "手動 DNS 開始時間無效" }
    }
}

data class DnsEvent(
    val eventId: String,
    val runId: String,
    val windowStart: Long,
    val windowEnd: Long,
    val device: String = Build.MODEL,
    val capturedAt: Long = System.currentTimeMillis(),
    val data: JSONObject
) {
    init {
        require(eventId.matches(Regex("[0-9a-f]{64}")) && isDnsRunId(runId)) { "DNS 紀錄識別碼無效" }
        require(windowStart in DNS_MIN_TIME until DNS_MAX_TIME && windowEnd in DNS_MIN_TIME until DNS_MAX_TIME &&
            capturedAt in DNS_MIN_TIME until DNS_MAX_TIME && windowStart < windowEnd && windowEnd <= capturedAt) {
            "DNS 紀錄區間或匯入時間無效"
        }
        require(device.isNotBlank() && device.length <= 256 && '\u0000' !in device) { "DNS 裝置名稱無效" }
        RethinkDnsSchema.validate(data)
        require(data.getLong("time") >= windowStart && data.getLong("time") < windowEnd) { "DNS 紀錄不在收集區間內" }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("eventId", eventId)
        put("runId", runId)
        put("windowStart", windowStart)
        put("windowEnd", windowEnd)
        put("device", device)
        put("capturedAt", capturedAt)
        put("data", JSONObject(data.toString()))
    }

    companion object {
        fun fromJson(value: JSONObject): DnsEvent = DnsEvent(
            eventId = value.getString("eventId"), runId = value.getString("runId"),
            windowStart = value.getLong("windowStart"), windowEnd = value.getLong("windowEnd"),
            data = value.getJSONObject("data"), device = value.getString("device"), capturedAt = value.getLong("capturedAt")
        )
    }
}

internal const val DNS_MIN_TIME = 946684800000L
internal const val DNS_MAX_TIME = 4102444800000L

private fun isDnsRunId(value: String): Boolean = runCatching {
    UUID.fromString(value).toString().equals(value, true)
}.getOrDefault(false)

class DnsCaptureStore(context: Context, private val databaseName: String = "dns_capture.db") {
    private val context = context.applicationContext
    val installationId: String by lazy {
        withDatabase { database ->
            database.rawQuery("SELECT value FROM dns_metadata WHERE name = 'installation_id'", null).use { cursor ->
                check(cursor.moveToFirst()) { "DNS 安裝識別碼遺失" }
                cursor.getString(0)
            }
        }
    }

    fun activeManualSession(): ManualDnsSession? = withDatabase { readManualSession(it) }

    fun startManualSession(startedAt: Long = System.currentTimeMillis(),
                           runId: String = UUID.randomUUID().toString()): ManualDnsSession = withDatabase { database ->
        val session = ManualDnsSession(runId, startedAt)
        database.beginTransaction()
        try {
            check(readManualSession(database) == null) { "已有進行中的手動 DNS 時段，請先結束或取消。" }
            check(readWindow(database, runId) == null) { "手動 DNS 執行識別碼已使用，請重新開始。" }
            database.insertOrThrow("dns_metadata", null, ContentValues().apply {
                put("name", MANUAL_SESSION_KEY)
                put("value", JSONObject().apply {
                    put("runId", session.runId)
                    put("startedAt", session.startedAt)
                }.toString())
            })
            database.setTransactionSuccessful()
            session
        } finally { database.endTransaction() }
    }

    fun finishManualSession(runId: String, endedAt: Long = System.currentTimeMillis()): DnsWindow = withDatabase { database ->
        database.beginTransaction()
        try {
            val session = readManualSession(database)
            val existing = readWindow(database, runId)
            val result = if (session?.runId != runId) {
                checkNotNull(existing) { "手動 DNS 時段已變更或不存在，未結束其他時段。" }
            } else {
                val requested = DnsWindow(runId, session.startedAt, endedAt)
                if (existing != null) {
                    check(existing.startedAt == requested.startedAt && existing.endedAt == requested.endedAt) {
                        "同一執行的 DNS 收集區間不可變更"
                    }
                } else {
                    database.insertOrThrow("dns_windows", null, ContentValues().apply {
                        put("run_id", requested.runId)
                        put("started_at", requested.startedAt)
                        put("ended_at", requested.endedAt)
                        put("status", requested.status)
                        put("message", requested.message)
                        put("record_count", requested.count)
                    })
                }
                check(database.delete("dns_metadata", "name = ?", arrayOf(MANUAL_SESSION_KEY)) == 1) {
                    "無法結束手動 DNS 時段"
                }
                existing ?: requested
            }
            database.setTransactionSuccessful()
            result
        } finally { database.endTransaction() }
    }

    fun cancelManualSession(runId: String): Boolean = withDatabase { database ->
        database.beginTransaction()
        try {
            val matching = readManualSession(database)?.runId == runId
            if (matching) {
                check(database.delete("dns_metadata", "name = ?", arrayOf(MANUAL_SESSION_KEY)) == 1) {
                    "無法取消手動 DNS 時段"
                }
            }
            database.setTransactionSuccessful()
            matching
        } finally { database.endTransaction() }
    }

    fun eventId(data: JSONObject): String {
        val identity = JSONArray().apply {
            put(installationId)
            put(data.getLong("id"))
            put(data.getLong("time"))
            put(data.getLong("uid"))
            put(data.getString("queryStr"))
            put(data.getString("typeName"))
        }.toString().toByteArray(Charsets.UTF_8)
        val hex = "0123456789abcdef"
        return buildString(64) {
            MessageDigest.getInstance("SHA-256").digest(identity).forEach { byte ->
                val value = byte.toInt() and 255
                append(hex[value ushr 4])
                append(hex[value and 15])
            }
        }
    }

    fun addWindow(runId: String, startedAt: Long, endedAt: Long) {
        val requested = DnsWindow(runId, startedAt, endedAt)
        withDatabase { database ->
            database.insertWithOnConflict("dns_windows", null, ContentValues().apply {
                put("run_id", runId)
                put("started_at", startedAt)
                put("ended_at", endedAt)
                put("status", "waiting")
                put("message", "")
                put("record_count", 0)
            }, SQLiteDatabase.CONFLICT_IGNORE)
            val saved = readWindow(database, runId)
            check(saved != null && saved.startedAt == requested.startedAt && saved.endedAt == requested.endedAt) {
                "同一執行的 DNS 收集區間不可變更"
            }
        }
    }

    fun pendingWindows(now: Long = System.currentTimeMillis()): List<DnsWindow> = withDatabase { database ->
        database.query("dns_windows", WINDOW_COLUMNS, "status != 'imported' AND ended_at <= ?", arrayOf(now.toString()),
            null, null, "ended_at ASC, started_at ASC, run_id ASC").use { cursor ->
            buildList { while (cursor.moveToNext()) add(readWindow(cursor)) }
        }
    }

    fun nextWindowTime(): Long? = withDatabase { database ->
        database.rawQuery("SELECT MIN(ended_at) FROM dns_windows WHERE status != 'imported'", null).use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else null
        }
    }

    fun window(runId: String): DnsWindow? = withDatabase { readWindow(it, runId) }

    fun markError(runId: String, message: String) {
        withDatabase { database ->
            database.update("dns_windows", ContentValues().apply {
                put("status", "error")
                put("message", message.replace("\u0000", "").take(1000))
            }, "run_id = ?", arrayOf(runId))
        }
    }

    fun importEvents(runId: String, events: List<DnsEvent>): Int {
        val target = window(runId) ?: error("找不到 DNS 收集區間")
        return importWindows(listOf(target)) { _, consume -> events.forEach(consume) }
    }

    internal fun importWindows(
        windows: List<DnsWindow>,
        readEvents: (DnsWindow, (DnsEvent) -> Unit) -> Unit
    ): Int = withDatabase { database ->
        require(windows.map { it.runId }.distinct().size == windows.size) { "DNS 收集區間重複" }
        var added = 0
        database.beginTransaction()
        try {
            windows.forEach { target ->
                val saved = readWindow(database, target.runId)
                check(saved != null && saved.startedAt == target.startedAt && saved.endedAt == target.endedAt) {
                    "DNS 收集區間已變更或不存在"
                }
                readEvents(target) { event ->
                    require(event.runId == target.runId && event.windowStart == target.startedAt && event.windowEnd == target.endedAt) {
                        "DNS 紀錄與收集區間不符"
                    }
                    RethinkDnsSchema.validate(event.data)
                    val result = database.insertWithOnConflict("dns_events", null, ContentValues().apply {
                        put("event_id", event.eventId)
                        put("occurred_at", event.data.getLong("time"))
                        put("payload", event.toJson().toString())
                        put("uploaded", 0)
                    }, SQLiteDatabase.CONFLICT_IGNORE)
                    if (result != -1L) added++
                    database.insertWithOnConflict("dns_window_events", null, ContentValues().apply {
                        put("run_id", target.runId)
                        put("event_id", event.eventId)
                    }, SQLiteDatabase.CONFLICT_IGNORE)
                }
                val count = database.rawQuery("SELECT COUNT(*) FROM dns_window_events WHERE run_id = ?",
                    arrayOf(target.runId)).use { cursor -> cursor.moveToFirst(); cursor.getInt(0) }
                database.update("dns_windows", ContentValues().apply {
                    put("status", "imported")
                    put("message", "")
                    put("record_count", count)
                }, "run_id = ?", arrayOf(target.runId))
            }
            database.setTransactionSuccessful()
            added
        } finally { database.endTransaction() }
    }

    fun pendingEvents(limit: Int = 50): List<DnsEvent> = withDatabase { database ->
        require(limit in 1..1000)
        database.query("dns_events", arrayOf("payload"), "uploaded = 0", null, null, null,
            "occurred_at ASC, rowid ASC", limit.toString()).use { cursor ->
            buildList { while (cursor.moveToNext()) add(DnsEvent.fromJson(JSONObject(cursor.getString(0)))) }
        }
    }

    fun acknowledge(ids: Collection<String>) {
        if (ids.isEmpty()) return
        withDatabase { database ->
            database.beginTransaction()
            try {
                ids.distinct().chunked(400).forEach { batch ->
                    database.update("dns_events", ContentValues().apply { put("uploaded", 1) },
                        "event_id IN (${batch.joinToString(",") { "?" }})", batch.toTypedArray())
                }
                database.setTransactionSuccessful()
            } finally { database.endTransaction() }
        }
    }

    fun pendingEventCount(): Int = withDatabase { database ->
        database.rawQuery("SELECT COUNT(*) FROM dns_events WHERE uploaded = 0", null).use { cursor ->
            cursor.moveToFirst()
            cursor.getInt(0)
        }
    }

    fun recentWindows(limit: Int = 5): List<DnsWindow> = withDatabase { database ->
        require(limit in 1..1000)
        database.query("dns_windows", WINDOW_COLUMNS, null, null, null, null,
            "started_at DESC, run_id ASC", limit.toString()).use { cursor ->
            buildList { while (cursor.moveToNext()) add(readWindow(cursor)) }
        }
    }

    private fun readManualSession(database: SQLiteDatabase): ManualDnsSession? =
        database.query("dns_metadata", arrayOf("value"), "name = ?", arrayOf(MANUAL_SESSION_KEY),
            null, null, null).use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val value = JSONObject(cursor.getString(0))
            val startedAt = value.get("startedAt")
            check(startedAt is Int || startedAt is Long) { "手動 DNS 開始時間資料無效" }
            ManualDnsSession(value.getString("runId"), (startedAt as Number).toLong())
        }

    private fun readWindow(database: SQLiteDatabase, runId: String): DnsWindow? =
        database.query("dns_windows", WINDOW_COLUMNS, "run_id = ?", arrayOf(runId), null, null, null).use { cursor ->
            if (cursor.moveToFirst()) readWindow(cursor) else null
        }

    private fun readWindow(cursor: Cursor): DnsWindow = DnsWindow(
        cursor.getString(0), cursor.getLong(1), cursor.getLong(2), cursor.getString(3), cursor.getString(4), cursor.getInt(5)
    )

    private fun <Result> withDatabase(action: (SQLiteDatabase) -> Result): Result = synchronized(databaseLock) {
        Database(context, databaseName).use { helper -> action(helper.writableDatabase) }
    }

    private class Database(context: Context, name: String) : SQLiteOpenHelper(context, name, null, 1) {
        override fun onCreate(database: SQLiteDatabase) {
            database.execSQL("CREATE TABLE dns_metadata (name TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL)")
            database.insertOrThrow("dns_metadata", null, ContentValues().apply {
                put("name", "installation_id")
                put("value", UUID.randomUUID().toString())
            })
            database.execSQL("CREATE TABLE dns_windows (run_id TEXT PRIMARY KEY NOT NULL, started_at INTEGER NOT NULL, " +
                "ended_at INTEGER NOT NULL, status TEXT NOT NULL, message TEXT NOT NULL, record_count INTEGER NOT NULL)")
            database.execSQL("CREATE INDEX dns_windows_pending ON dns_windows(status, ended_at)")
            database.execSQL("CREATE TABLE dns_events (event_id TEXT PRIMARY KEY NOT NULL, occurred_at INTEGER NOT NULL, " +
                "payload TEXT NOT NULL, uploaded INTEGER NOT NULL CHECK(uploaded IN (0, 1)))")
            database.execSQL("CREATE INDEX dns_events_pending ON dns_events(uploaded, occurred_at)")
            database.execSQL("CREATE TABLE dns_window_events (run_id TEXT NOT NULL, event_id TEXT NOT NULL, PRIMARY KEY(run_id, event_id))")
        }

        override fun onUpgrade(database: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    }

    companion object {
        private val databaseLock = Any()
        private const val MANUAL_SESSION_KEY = "manual_dns_session"
        private val WINDOW_COLUMNS = arrayOf("run_id", "started_at", "ended_at", "status", "message", "record_count")
    }
}
