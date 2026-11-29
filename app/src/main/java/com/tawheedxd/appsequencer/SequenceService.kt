package com.tawheedxd.appsequencer

import android.app.Activity
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.lang.ref.WeakReference
import java.util.UUID

class SequenceService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var store: SequenceStore
    private var sequence: Sequence? = null
    private var index = 0
    private var nextAt = 0L
    private var overlay: LinearLayout? = null
    private var overlayText: TextView? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var runToken = ""
    private var source = "manual"
    private var scheduledAt: Long? = null
    private var planName = ""
    private var firstLaunchAt = 0L
    private var started = false
    private var finished = false
    private var runStatus = "準備啟動…"

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        store = SequenceStore(this)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "App 啟動流程", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            finishRun("已停止執行")
            return START_NOT_STICKY
        }
        if (instance != null) {
            val incomingPlan = intent?.getStringExtra(EXTRA_PLAN_NAME)?.take(40).orEmpty()
            store.log("${if (incomingPlan.isBlank()) "" else "「$incomingPlan」"}已有流程執行中，本次新請求略過。")
            return START_NOT_STICKY
        }
        planName = intent?.getStringExtra(EXTRA_PLAN_NAME)?.take(40).orEmpty()
        runStatus = describe("準備啟動…")
        if (DnsExportBridge.isActive()) DnsExportBridge.cancel(this, "啟動流程開始，已停止 DNS 畫面自動操作；請確認 VPN 狀態後重試。")
        try {
            val notification = notification(runStatus, true)
            if (Build.VERSION.SDK_INT >= 34) startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            else startForeground(NOTIFICATION_ID, notification)
            synchronized(DnsExportBridge.lock) {
                check(DnsCaptureStore(this).activeManualSession() == null) { "手動 DNS 時段進行中，本次啟動流程略過。" }
                activeService = WeakReference(this)
            }
            val requested = Sequence.decode(intent?.getStringExtra(EXTRA_SEQUENCE))
            checkNotNull(requested) { "流程資料無效" }
            check(requested.problem() == null) { requested.problem().orEmpty() }
            check(Settings.canDrawOverlays(this)) { "請允許「顯示在其他 App 上層」。" }
            check(!getSystemService(KeyguardManager::class.java).isKeyguardLocked) { "手機尚未解鎖，本次未執行。" }
            check(AppCatalog.missing(this, requested) == null) { "流程中的 App 已移除或無法啟動。" }
            sequence = requested
            source = if (intent?.getStringExtra(EXTRA_SOURCE) == "scheduled") "scheduled" else "manual"
            scheduledAt = intent?.getLongExtra(EXTRA_SCHEDULED_AT, 0L)?.takeIf { it > 0 }
            runToken = UUID.randomUUID().toString()
            wakeLock = getSystemService(PowerManager::class.java).newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK, "$packageName:sequence").apply {
                acquire((requested.durationSeconds() + 120) * 1000)
            }
            showOverlay()
            startActivity(Intent(this, WakeActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                putExtra(EXTRA_TOKEN, runToken)
            })
            handler.postDelayed({ if (!started) finishRun("系統未允許切換畫面，請確認上層顯示權限後重試。") }, 10000)
        } catch (failure: Exception) {
            finishRun("啟動失敗：${failure.message ?: failure.javaClass.simpleName}")
        }
        return START_NOT_STICKY
    }

    fun begin(token: String) {
        if (token != runToken || started || finished) return
        started = true
        handler.removeCallbacksAndMessages(null)
        store.log(describe("流程開始，共 ${sequence?.steps?.size} 個 App"))
        openStep()
    }

    private fun openStep() {
        if (finished) return
        val plan = sequence ?: return
        if (getSystemService(KeyguardManager::class.java).isKeyguardLocked) {
            finishRun("手機已鎖定，流程停止。")
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            finishRun("上層顯示權限已關閉，流程停止。")
            return
        }
        val step = plan.steps[index]
        val occurredAt = System.currentTimeMillis()
        try {
            val launch = packageManager.getLaunchIntentForPackage(step.packageName)
                ?: error("找不到 ${step.label}")
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            startActivity(launch)
        } catch (failure: Exception) {
            recordUsage(step, occurredAt, "launch_failed", failure.message.orEmpty())
            finishRun("無法開啟 ${step.label}：${failure.message}")
            return
        }
        recordUsage(step, occurredAt, "launch_requested")
        if (firstLaunchAt == 0L) firstLaunchAt = occurredAt
        store.log(describe("${index + 1}/${plan.steps.size} 已送出開啟要求：${step.label}"))
        if (index == plan.steps.lastIndex) {
            runCatching { DnsAutomation.completed(this, runToken, firstLaunchAt, occurredAt) }
                .onFailure { store.log("無法安排 DNS 匯出：${it.javaClass.simpleName}") }
            finishRun("流程完成，共送出 ${plan.steps.size} 個 App 開啟要求")
            return
        }
        nextAt = SystemClock.elapsedRealtime() + step.waitSeconds * 1000L
        tick()
    }

    private fun recordUsage(step: LaunchStep, occurredAt: Long, result: String, error: String = "") {
        runCatching {
            UsageSync.record(this, UsageEvent(
                occurredAt = occurredAt, appName = step.label.take(128), packageName = step.packageName,
                source = source, scheduledAt = scheduledAt, stepIndex = index + 1,
                stepCount = sequence?.steps?.size ?: 1, result = result,
                error = error.take(1000), runId = runToken
            ))
        }.onFailure { failure ->
            runCatching { store.log("使用紀錄儲存失敗：${failure.javaClass.simpleName}") }
        }
    }

    private fun tick() {
        if (finished) return
        val plan = sequence ?: return
        if (getSystemService(KeyguardManager::class.java).isKeyguardLocked) {
            finishRun("手機已鎖定，流程停止。")
            return
        }
        val remaining = nextAt - SystemClock.elapsedRealtime()
        if (remaining <= 0) {
            index++
            openStep()
            return
        }
        runStatus = describe("${index + 1}/${plan.steps.size} ${plan.steps[index].label}\n${(remaining + 999) / 1000} 秒後 → ${plan.steps[index + 1].label}")
        overlayText?.text = runStatus
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(runStatus, true))
        handler.postDelayed({ tick() }, minOf(1000, remaining))
    }

    private fun showOverlay() {
        val density = resources.displayMetrics.density
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((12 * density).toInt(), (6 * density).toInt(), (6 * density).toInt(), (6 * density).toInt())
            background = GradientDrawable().apply { setColor(Color.rgb(23, 48, 49)); cornerRadius = 18 * density }
        }
        overlayText = TextView(this).apply { setTextColor(Color.WHITE); textSize = 12f; text = runStatus }
        panel.addView(overlayText, LinearLayout.LayoutParams(0, -2, 1f))
        panel.addView(Button(this).apply {
            text = "停止"
            textSize = 12f
            setOnClickListener { finishRun("已停止執行") }
        }, LinearLayout.LayoutParams((68 * density).toInt(), (48 * density).toInt()))
        val params = WindowManager.LayoutParams((280 * density).toInt(), -2,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.END; y = (60 * density).toInt(); x = (12 * density).toInt() }
        getSystemService(WindowManager::class.java).addView(panel, params)
        overlay = panel
    }

    private fun notification(message: String, running: Boolean): Notification {
        val open = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_app)
            .setContentTitle("App 定時啟動器").setContentText(message.replace('\n', ' '))
            .setContentIntent(open).setOnlyAlertOnce(true).setOngoing(running).setAutoCancel(!running)
            .apply {
                if (running) addAction(Notification.Action.Builder(null, "停止",
                    PendingIntent.getService(this@SequenceService, 2,
                        Intent(this@SequenceService, SequenceService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)).build())
            }.build()
    }

    private fun describe(message: String): String = if (planName.isBlank()) message else "「$planName」$message"

    private fun finishRun(message: String) {
        if (finished) return
        finished = true
        store.log(describe(message))
        release()
        stopForeground(STOP_FOREGROUND_REMOVE)
        runCatching { getSystemService(NotificationManager::class.java).notify(RESULT_ID, notification(describe(message), false)) }
        stopSelf()
    }

    private fun release() {
        handler.removeCallbacksAndMessages(null)
        overlay?.let { panel -> runCatching { getSystemService(WindowManager::class.java).removeView(panel) } }
        overlay = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    override fun onDestroy() {
        if (!finished && started) store.log(describe("執行服務已結束，剩餘步驟未執行。"))
        release()
        if (instance === this) activeService.clear()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "sequence_execution"
        private const val NOTIFICATION_ID = 10
        private const val RESULT_ID = 11
        private const val ACTION_STOP = "stop"
        private const val EXTRA_SEQUENCE = "sequence"
        private const val EXTRA_TOKEN = "run_token"
        private const val EXTRA_SOURCE = "source"
        private const val EXTRA_SCHEDULED_AT = "scheduled_at"
        private const val EXTRA_PLAN_NAME = "plan_name"
        private var activeService = WeakReference<SequenceService>(null)
        val instance: SequenceService? get() = activeService.get()
        fun currentStatus(): String? = instance?.takeUnless { it.finished }?.runStatus

        fun launch(context: Context, sequence: Sequence, source: String = "manual", scheduledAt: Long? = null, planName: String? = null): String? {
            if (instance != null) return "已有流程執行中，請先停止。"
            try {
                if (DnsCaptureStore(context).activeManualSession() != null) return "手動 DNS 時段進行中，本次流程略過；請先結束或取消手動時段。"
            } catch (_: Exception) { return "無法確認手動 DNS 狀態，本次流程未啟動。" }
            sequence.problem()?.let { return it }
            if (!Settings.canDrawOverlays(context)) return "請先允許「顯示在其他 App 上層」。"
            AppCatalog.missing(context, sequence)?.let { return "找不到 ${it.label}，請重新選擇 App。" }
            return try {
                context.startForegroundService(Intent(context, SequenceService::class.java)
                    .putExtra(EXTRA_SEQUENCE, sequence.encode()).putExtra(EXTRA_SOURCE, source)
                    .putExtra(EXTRA_SCHEDULED_AT, scheduledAt ?: 0L).putExtra(EXTRA_PLAN_NAME, planName?.take(40)))
                null
            } catch (failure: Exception) { "無法啟動流程：${failure.message}" }
        }

        fun stop() {
            instance?.finishRun("已停止執行")
        }

        fun startFromWake(token: String) { instance?.begin(token) }
    }
}

class WakeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(TextView(this).apply { text = "正在啟動 App 流程…"; gravity = Gravity.CENTER; textSize = 20f })
    }

    override fun onResume() {
        super.onResume()
        window.decorView.postDelayed({
            SequenceService.startFromWake(intent.getStringExtra("run_token").orEmpty())
            finish()
        }, 250)
    }
}
