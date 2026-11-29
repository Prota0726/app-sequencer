package com.tawheedxd.appsequencer

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build

object SequenceScheduler {
    private val schedulingLock = Any()

    fun canSchedule(context: Context): Boolean = Build.VERSION.SDK_INT < 31 ||
        context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()

    private fun pending(context: Context, schedule: ScheduledSequence, flags: Int): PendingIntent? =
        PendingIntent.getBroadcast(context, 0,
            Intent(context, ScheduleReceiver::class.java).setData(Uri.parse("appsequencer://schedule/${schedule.token}")),
            flags or PendingIntent.FLAG_IMMUTABLE)

    private fun arm(context: Context, schedule: ScheduledSequence) {
        check(canSchedule(context)) { "請先允許「鬧鐘與提醒」。" }
        context.getSystemService(AlarmManager::class.java).setExactAndAllowWhileIdle(
            AlarmManager.RTC_WAKEUP, schedule.at,
            checkNotNull(pending(context, schedule, PendingIntent.FLAG_UPDATE_CURRENT)))
    }

    fun save(context: Context, sequence: Sequence, at: Long = ScheduleTime.next(sequence.hour, sequence.minute),
             planId: String? = null): ScheduledSequence = synchronized(schedulingLock) {
        require(sequence.problem() == null) { sequence.problem().orEmpty() }
        require(at > System.currentTimeMillis()) { "請選擇未來的時間。" }
        val store = SequenceStore(context)
        val plan = findPlan(store, planId)
        val previous = plan.schedule
        val schedule = ScheduledSequence(sequence, at)
        arm(context, schedule)
        try { store.saveSchedule(schedule, plan.id) }
        catch (failure: Exception) { cancelAlarm(context, schedule); throw failure }
        previous?.let { cancelAlarm(context, it) }
        store.log("「${plan.name}」已設定${if (sequence.daily) "每日" else "單次"}排程")
        schedule
    }

    private fun cancelAlarm(context: Context, schedule: ScheduledSequence) {
        pending(context, schedule, PendingIntent.FLAG_NO_CREATE)?.let { operation ->
            context.getSystemService(AlarmManager::class.java).cancel(operation)
            operation.cancel()
        }
    }

    fun cancel(context: Context, planId: String? = null): Unit = synchronized(schedulingLock) {
        val store = SequenceStore(context)
        val plan = findPlan(store, planId)
        store.saveSchedule(null, plan.id)
        plan.schedule?.let { cancelAlarm(context, it) }
    }

    fun delete(context: Context, planId: String) = synchronized(schedulingLock) {
        val store = SequenceStore(context)
        val plan = findPlan(store, planId)
        store.deletePlan(plan.id)
        plan.schedule?.let { cancelAlarm(context, it) }
        store.log("已刪除計畫「${plan.name}」")
    }

    fun restore(context: Context, recalculateDaily: Boolean = false) = synchronized(schedulingLock) {
        val store = SequenceStore(context)
        store.plans().forEach { plan ->
            val schedule = plan.schedule ?: return@forEach
            runCatching {
                val expired = schedule.at <= System.currentTimeMillis()
                when {
                    !schedule.sequence.daily && expired -> {
                        cancel(context, plan.id)
                        store.log("「${plan.name}」單次排程已過期，未補執行；請重新設定時間。")
                    }
                    !canSchedule(context) -> Unit
                    schedule.sequence.daily && (expired || recalculateDaily) ->
                        save(context, schedule.sequence, planId = plan.id)
                    else -> arm(context, schedule)
                }
            }.onFailure { store.log("恢復「${plan.name}」排程失敗：${it.message}") }
        }
    }

    internal fun trigger(context: Context, token: String) = synchronized(schedulingLock) {
        val store = SequenceStore(context)
        val plan = store.plans().firstOrNull { it.schedule?.token == token } ?: return@synchronized
        val schedule = plan.schedule ?: return@synchronized
        val now = System.currentTimeMillis()
        if (now < schedule.at - 1000) return@synchronized
        cancel(context, plan.id)
        if (schedule.sequence.daily) {
            runCatching { save(context, schedule.sequence, planId = plan.id) }
                .onFailure { store.log("「${plan.name}」無法安排明日排程：${it.message}") }
        }
        if (now - schedule.at > 300000) {
            store.log("「${plan.name}」排程延遲超過 5 分鐘，本次略過。")
            return@synchronized
        }
        store.log("「${plan.name}」排程時間已到")
        SequenceService.launch(context, schedule.sequence, "scheduled", schedule.at, plan.name)
            ?.let { store.log("「${plan.name}」$it") }
    }

    private fun findPlan(store: SequenceStore, planId: String?): SequencePlan =
        if (planId == null) store.selectedPlan()
        else store.plans().firstOrNull { it.id == planId } ?: error("找不到指定計畫。")
}

class ScheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val token = intent.data?.lastPathSegment ?: return
        runCatching { SequenceScheduler.trigger(context, token) }
            .onFailure { SequenceStore(context).log("處理排程失敗：${it.message}") }
    }
}

class RestoreReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in setOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED,
                Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED,
                AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED)) return
        runCatching { SequenceScheduler.restore(context,
            intent.action == Intent.ACTION_TIME_CHANGED || intent.action == Intent.ACTION_TIMEZONE_CHANGED) }
            .onFailure { SequenceStore(context).log("恢復排程失敗：${it.message}") }
        UsageSync.schedule(context)
        DnsExportBridge.recoverInterrupted(context)
        DnsAutomation.schedule(context)
    }
}
