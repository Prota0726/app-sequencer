package com.tawheedxd.appsequencer

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Build
import org.json.JSONObject
import java.util.UUID

data class UsageEvent(
    val appName: String,
    val packageName: String,
    val eventId: String = UUID.randomUUID().toString(),
    val occurredAt: Long = System.currentTimeMillis(),
    val source: String = "manual",
    val scheduledAt: Long? = null,
    val stepIndex: Int = 1,
    val stepCount: Int = 1,
    val result: String = "launch_requested",
    val error: String = "",
    val runId: String = UUID.randomUUID().toString(),
    val device: String = Build.MODEL
) {
    init {
        require(eventId.matches(IDENTIFIER) && runId.matches(IDENTIFIER)) { "紀錄識別碼無效" }
        require(occurredAt in MIN_TIMESTAMP until MAX_TIMESTAMP &&
            (scheduledAt == null || scheduledAt in MIN_TIMESTAMP until MAX_TIMESTAMP)) { "紀錄時間無效" }
        require(appName.isNotBlank() && appName.length <= 128) { "App 名稱無效" }
        require(packageName.isNotBlank() && packageName.length <= 255) { "App 套件名稱無效" }
        require(source in setOf("manual", "scheduled")) { "啟動來源無效" }
        require(stepCount in 1..20 && stepIndex in 1..stepCount) { "流程步驟無效" }
        require(result in setOf("launch_requested", "launch_failed")) { "開啟結果無效" }
        require(error.length <= 2000 && device.isNotBlank() && device.length <= 256) { "紀錄內容過長或不完整" }
        require(listOf(appName, packageName, error, device).none { '\u0000' in it }) { "紀錄文字包含無效字元" }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("eventId", eventId)
        put("occurredAt", occurredAt)
        put("appName", appName)
        put("packageName", packageName)
        put("source", source)
        put("scheduledAt", scheduledAt ?: JSONObject.NULL)
        put("stepIndex", stepIndex)
        put("stepCount", stepCount)
        put("result", result)
        put("error", error)
        put("runId", runId)
        put("device", device)
    }

    companion object {
        private val IDENTIFIER = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
        private const val MIN_TIMESTAMP = 946684800000L
        private const val MAX_TIMESTAMP = 4102444800000L

        fun fromJson(json: JSONObject): UsageEvent = UsageEvent(
            appName = json.getString("appName"),
            packageName = json.getString("packageName"),
            eventId = json.getString("eventId"),
            occurredAt = json.getLong("occurredAt"),
            source = json.getString("source"),
            scheduledAt = if (json.isNull("scheduledAt")) null else json.getLong("scheduledAt"),
            stepIndex = json.getInt("stepIndex"),
            stepCount = json.getInt("stepCount"),
            result = json.getString("result"),
            error = json.getString("error"),
            runId = json.getString("runId"),
            device = json.getString("device")
        )
    }
}

data class UsageLogEntry(val event: UsageEvent, val uploaded: Boolean)

class UsageLogStore(context: Context, private val databaseName: String = "app_usage.db") {
    private val context = context.applicationContext

    fun record(event: UsageEvent) {
        withDatabase { database ->
            database.insertWithOnConflict("usage_events", null, ContentValues().apply {
                put("event_id", event.eventId)
                put("occurred_at", event.occurredAt)
                put("payload", event.toJson().toString())
                put("uploaded", 0)
            }, SQLiteDatabase.CONFLICT_IGNORE)
        }
    }

    fun pending(limit: Int = 50): List<UsageEvent> = withDatabase { database ->
        require(limit in 1..1000)
        database.query("usage_events", arrayOf("payload"), "uploaded = 0", null, null, null,
            "occurred_at ASC, rowid ASC", limit.toString()).use { cursor ->
            buildList { while (cursor.moveToNext()) add(UsageEvent.fromJson(JSONObject(cursor.getString(0)))) }
        }
    }

    fun acknowledge(ids: Collection<String>) {
        if (ids.isEmpty()) return
        withDatabase { database ->
            database.beginTransaction()
            try {
                ids.distinct().chunked(400).forEach { batch ->
                    database.update("usage_events", ContentValues().apply { put("uploaded", 1) },
                        "event_id IN (${batch.joinToString(",") { "?" }})", batch.toTypedArray())
                }
                database.execSQL("DELETE FROM usage_events WHERE uploaded = 1 AND event_id NOT IN " +
                    "(SELECT event_id FROM usage_events WHERE uploaded = 1 ORDER BY occurred_at DESC, rowid DESC LIMIT 1000)")
                database.setTransactionSuccessful()
            } finally { database.endTransaction() }
        }
    }

    fun pendingCount(): Int = withDatabase { database ->
        database.rawQuery("SELECT COUNT(*) FROM usage_events WHERE uploaded = 0", null).use { cursor ->
            cursor.moveToFirst()
            cursor.getInt(0)
        }
    }

    fun recent(limit: Int = 20): List<UsageLogEntry> = withDatabase { database ->
        require(limit in 1..2000)
        database.query("usage_events", arrayOf("payload", "uploaded"), null, null, null, null,
            "occurred_at DESC, rowid DESC", limit.toString()).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(UsageLogEntry(
                    UsageEvent.fromJson(JSONObject(cursor.getString(0))), cursor.getInt(1) == 1))
            }
        }
    }

    private fun <Result> withDatabase(action: (SQLiteDatabase) -> Result): Result = synchronized(databaseLock) {
        Database(context, databaseName).use { helper -> action(helper.writableDatabase) }
    }

    private class Database(context: Context, name: String) : SQLiteOpenHelper(context, name, null, 1) {
        override fun onCreate(database: SQLiteDatabase) {
            database.execSQL("CREATE TABLE usage_events (event_id TEXT PRIMARY KEY NOT NULL, " +
                "occurred_at INTEGER NOT NULL, payload TEXT NOT NULL, uploaded INTEGER NOT NULL DEFAULT 0 CHECK(uploaded IN (0, 1)))")
            database.execSQL("CREATE INDEX usage_events_pending ON usage_events(uploaded, occurred_at)")
        }

        override fun onUpgrade(database: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    }

    companion object {
        private val databaseLock = Any()
    }
}
