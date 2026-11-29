package com.tawheedxd.appsequencer

import android.content.Context
import android.content.Intent
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import java.util.UUID

data class LaunchStep(val packageName: String, val label: String, val waitSeconds: Int = 30)

data class Sequence(val steps: List<LaunchStep>, val hour: Int, val minute: Int, val daily: Boolean = false) {
    fun problem(): String? = when {
        steps.isEmpty() -> "請至少加入一個 App。"
        steps.size > 20 -> "每個流程最多 20 個步驟。"
        hour !in 0..23 || minute !in 0..59 -> "排程時間不正確。"
        steps.any { it.packageName.isBlank() || it.label.isBlank() } -> "App 資料不完整，請重新選擇。"
        steps.any { it.waitSeconds !in 1..3600 } -> "等待時間請輸入 1 至 3600 秒。"
        durationSeconds() > 28800 -> "整個流程的等待時間不可超過 8 小時。"
        else -> null
    }

    fun durationSeconds(): Long = steps.dropLast(1).sumOf { it.waitSeconds.toLong() }

    fun encode(): String = JSONObject().apply {
        put("hour", hour)
        put("minute", minute)
        put("daily", daily)
        put("steps", JSONArray().apply {
            steps.forEach { step -> put(JSONObject().apply {
                put("package", step.packageName)
                put("label", step.label)
                put("wait", step.waitSeconds)
            }) }
        })
    }.toString()

    companion object {
        fun decode(value: String?): Sequence? = runCatching {
            val json = JSONObject(value ?: return null)
            val entries = json.getJSONArray("steps")
            Sequence(List(entries.length()) { index ->
                val entry = entries.getJSONObject(index)
                LaunchStep(entry.getString("package"), entry.getString("label"), entry.getInt("wait"))
            }, json.getInt("hour"), json.getInt("minute"), json.getBoolean("daily"))
        }.getOrNull()

        fun default(): Sequence {
            val time = java.time.LocalTime.now().plusMinutes(5)
            return Sequence(listOf(
                LaunchStep("com.maicoin.max", "MAX"),
                LaunchStep("com.xrex.mobile", "XREX")
            ), time.hour, time.minute)
        }
    }
}

object ScheduleTime {
    fun next(hour: Int, minute: Int, now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): Long {
        require(hour in 0..23 && minute in 0..59)
        val current = Instant.ofEpochMilli(now).atZone(zone)
        var date = current.toLocalDate()
        var candidate = date.atTime(hour, minute).atZone(zone)
        if (!candidate.toInstant().isAfter(current.toInstant())) {
            date = date.plusDays(1)
            candidate = date.atTime(hour, minute).atZone(zone)
        }
        return candidate.toInstant().toEpochMilli()
    }
}

data class ScheduledSequence(val sequence: Sequence, val at: Long, val token: String = UUID.randomUUID().toString())

data class SequencePlan(val id: String, val name: String, val draft: Sequence, val schedule: ScheduledSequence? = null)

class SequenceStore(context: Context, name: String = "app_sequences") {
    private val preferences = context.getSharedPreferences(name, Context.MODE_PRIVATE)

    fun plans(): List<SequencePlan> = synchronized(storageLock) { readState().plans }

    fun selectedPlan(): SequencePlan = synchronized(storageLock) {
        val state = readState()
        plan(state, null)
    }

    fun selectPlan(id: String) = synchronized(storageLock) {
        val state = readState()
        plan(state, id)
        writeState(state.copy(selectedId = id))
    }

    fun createPlan(name: String, draft: Sequence): SequencePlan = synchronized(storageLock) {
        val state = readState()
        require(state.plans.size < MAX_PLANS) { "最多可建立 $MAX_PLANS 個計畫。" }
        val created = SequencePlan(UUID.randomUUID().toString(), checkedName(name), draft)
        writeState(state.copy(plans = state.plans + created))
        created
    }

    fun renamePlan(id: String, name: String) = synchronized(storageLock) {
        val state = readState()
        val previous = plan(state, id)
        replace(state, previous.copy(name = checkedName(name)))
    }

    fun deletePlan(id: String) = synchronized(storageLock) {
        val state = readState()
        plan(state, id)
        require(state.plans.size > 1) { "至少必須保留一個計畫。" }
        val remaining = state.plans.filterNot { it.id == id }
        writeState(PlanState(remaining, if (state.selectedId == id) remaining.first().id else state.selectedId))
    }

    fun draft(planId: String? = null): Sequence = synchronized(storageLock) { plan(readState(), planId).draft }

    fun saveDraft(sequence: Sequence, planId: String? = null) = synchronized(storageLock) {
        val state = readState()
        replace(state, plan(state, planId).copy(draft = sequence))
    }

    fun scheduled(planId: String? = null): ScheduledSequence? = synchronized(storageLock) {
        plan(readState(), planId).schedule
    }

    fun saveSchedule(schedule: ScheduledSequence?, planId: String? = null) = synchronized(storageLock) {
        val state = readState()
        val target = plan(state, planId)
        require(schedule == null || state.plans.none { it.id != target.id && it.schedule?.token == schedule.token }) {
            "不同計畫的排程識別碼不可重複。"
        }
        replace(state, target.copy(schedule = schedule))
    }

    fun nextScheduled(notBefore: Long = Long.MIN_VALUE): ScheduledSequence? = synchronized(storageLock) {
        readState().plans.mapNotNull { it.schedule }.filter { it.at >= notBefore }.minByOrNull { it.at }
    }

    private fun plan(state: PlanState, id: String?): SequencePlan =
        state.plans.firstOrNull { it.id == (id ?: state.selectedId) } ?: error("找不到指定計畫。")

    private fun replace(state: PlanState, updated: SequencePlan) {
        writeState(state.copy(plans = state.plans.map { if (it.id == updated.id) updated else it }))
    }

    private fun readState(): PlanState {
        val encoded = preferences.getString(PLANS_KEY, null)
        if (encoded == null) {
            val legacySequence = Sequence.decode(preferences.getString("scheduled", null))
            val legacyToken = preferences.getString("token", null)
            val legacySchedule = if (legacySequence != null && legacyToken != null) {
                ScheduledSequence(legacySequence, preferences.getLong("at", 0), legacyToken)
            } else null
            val initial = SequencePlan(UUID.randomUUID().toString(), "預設計畫",
                Sequence.decode(preferences.getString("draft", null)) ?: Sequence.default(), legacySchedule)
            return PlanState(listOf(initial), initial.id).also { writeState(it) }
        }
        val entries = JSONArray(encoded)
        check(entries.length() in 1..MAX_PLANS) { "計畫資料數量不正確。" }
        val plans = List(entries.length()) { index ->
            val entry = entries.getJSONObject(index)
            val draft = checkNotNull(Sequence.decode(entry.getJSONObject("draft").toString())) { "計畫草稿損毀。" }
            val savedSchedule = if (entry.isNull("schedule")) null else entry.getJSONObject("schedule").let { saved ->
                ScheduledSequence(checkNotNull(Sequence.decode(saved.getJSONObject("sequence").toString())) {
                    "計畫排程損毀。"
                }, saved.getLong("at"), saved.getString("token"))
            }
            SequencePlan(entry.getString("id"), checkedName(entry.getString("name")), draft, savedSchedule)
        }
        check(plans.all { it.id.isNotBlank() } && plans.map { it.id }.distinct().size == plans.size) {
            "計畫識別碼不正確。"
        }
        val tokens = plans.mapNotNull { it.schedule?.token }
        check(tokens.distinct().size == tokens.size) { "計畫排程識別碼重複。" }
        val selected = preferences.getString(SELECTED_KEY, null)
        return PlanState(plans, selected?.takeIf { candidate -> plans.any { it.id == candidate } } ?: plans.first().id)
    }

    private fun writeState(state: PlanState) {
        val encoded = JSONArray().apply {
            state.plans.forEach { plan -> put(JSONObject().apply {
                put("id", plan.id)
                put("name", plan.name)
                put("draft", JSONObject(plan.draft.encode()))
                put("schedule", plan.schedule?.let { schedule -> JSONObject().apply {
                    put("sequence", JSONObject(schedule.sequence.encode()))
                    put("at", schedule.at)
                    put("token", schedule.token)
                } } ?: JSONObject.NULL)
            }) }
        }.toString()
        check(preferences.edit().putString(PLANS_KEY, encoded).putString(SELECTED_KEY, state.selectedId)
            .remove("draft").remove("scheduled").remove("at").remove("token").commit()) { "無法儲存計畫。" }
    }

    private fun checkedName(name: String): String {
        val trimmed = name.trim()
        require(trimmed.length in 1..40 && '\u0000' !in trimmed && '\n' !in trimmed && '\r' !in trimmed) {
            "計畫名稱請輸入 1 至 40 個字，且不可換行。"
        }
        return trimmed
    }

    fun log(message: String): Unit = synchronized(storageLock) {
        val time = java.text.SimpleDateFormat("MM/dd HH:mm:ss", java.util.Locale.TAIWAN).format(java.util.Date())
        val rows = listOf("$time  $message") + logs()
        preferences.edit().putString("log", rows.take(60).joinToString("\n")).apply()
        android.util.Log.i("AppSequencer", message)
    }

    fun logs(): List<String> = preferences.getString("log", "").orEmpty().lines().filter { it.isNotBlank() }

    private data class PlanState(val plans: List<SequencePlan>, val selectedId: String)

    companion object {
        const val MAX_PLANS = 20
        private const val PLANS_KEY = "plans_v1"
        private const val SELECTED_KEY = "selected_plan_id"
        private val storageLock = Any()
    }
}

object AppCatalog {
    val favorites = linkedMapOf(
        "com.maicoin.max" to "MAX", "com.xrex.mobile" to "XREX",
        "com.bitoex.bitopronew" to "BitoPro", "com.hoyabit.cex" to "HOYA BIT",
        "com.maicoin.maicoin" to "MaiCoin", "io.zonewallet" to "ZONE Wallet", "tw.com.atrix" to "ATRIX"
    )

    fun installed(context: Context): List<LaunchStep> {
        val manager = context.packageManager
        val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return manager.queryIntentActivities(query, 0).map { entry ->
            val packageName = entry.activityInfo.packageName
            LaunchStep(packageName, favorites[packageName] ?: entry.loadLabel(manager).toString())
        }.filter { it.packageName != context.packageName }
            .distinctBy { it.packageName }
            .sortedWith(compareBy<LaunchStep> { favorites.keys.indexOf(it.packageName).let { position -> if (position < 0) 100 else position } }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.label })
    }

    fun search(apps: List<LaunchStep>, query: String): List<LaunchStep> {
        val keyword = searchKey(query)
        if (keyword.isEmpty()) return apps
        return apps.filter { searchKey(it.label).contains(keyword) || searchKey(it.packageName).contains(keyword) }
    }

    private fun searchKey(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFKC)
        .lowercase(Locale.ROOT).filterNot { it.isWhitespace() }

    fun missing(context: Context, sequence: Sequence): LaunchStep? = sequence.steps.firstOrNull {
        context.packageManager.getLaunchIntentForPackage(it.packageName) == null
    }
}
