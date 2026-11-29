package com.tawheedxd.appsequencer

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.lang.ref.WeakReference
import java.util.UUID

internal data class DnsExportRequest(
    val id: String,
    val runIds: List<String>,
    val expiresAt: Long,
    val expiresElapsed: Long,
    var created: Boolean = false,
    var opened: Boolean = false,
    var archiveReady: Boolean = false,
    var backupSucceeded: Boolean = false
) {
    val filename: String get() = "dns-$id.rbk"
}

object DnsExportBridge {
    const val RETHINK_PACKAGE = "com.celzero.bravedns"
    const val ROOT_TITLE = "App啟動器 DNS 接收"
    internal const val MAX_BACKUP_BYTES = 128L * 1024 * 1024
    internal val lock = Any()
    private const val PREFS = "dns_export_bridge"
    private val handler = Handler(Looper.getMainLooper())
    private var request: DnsExportRequest? = null
    private var service = WeakReference<DnsExportAccessibilityService>(null)
    private var stopWriter: (() -> Unit)? = null

    fun isEnabled(context: Context): Boolean {
        val expected = ComponentName(context, DnsExportAccessibilityService::class.java)
        return context.getSystemService(AccessibilityManager::class.java)
            .getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            .any { ComponentName(it.resolveInfo.serviceInfo.packageName, it.resolveInfo.serviceInfo.name) == expected }
    }

    fun isActive(): Boolean = synchronized(lock) { request != null }

    fun start(context: Context, runIds: List<String>): Boolean {
        val app = context.applicationContext
        if (runIds.isEmpty() || runIds.any { runCatching { UUID.fromString(it).toString() != it }.getOrDefault(true) }) return false
        if (!DnsSettings(app).enabled || DnsSettings(app).inbox.isNotEmpty()) return false
        if (!isEnabled(app) || service.get() == null || isLocked(app) || SequenceService.instance != null) return false
        val launch = app.packageManager.getLaunchIntentForPackage(RETHINK_PACKAGE) ?: return false
        synchronized(lock) {
            if (request != null) return false
            recoverInterrupted(app)
            val pending = DnsExportRequest(UUID.randomUUID().toString(), runIds.distinct(),
                System.currentTimeMillis() + 120000, SystemClock.elapsedRealtime() + 120000)
            val directory = backupDirectory(app)
            if (!directory.exists() && !directory.mkdirs()) return false
            directory.listFiles()?.filter { it.isFile }?.forEach { it.delete() }
            if (!app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putString("id", pending.id).putString("runs", JSONArray(pending.runIds).toString())
                    .putLong("expires", pending.expiresAt).commit()) return false
            request = pending
        }
        handler.post {
            runCatching {
                service.get()?.begin()
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                app.startActivity(launch)
            }.onFailure { cancel(app, "無法開啟 RethinkDNS；請先開啟並解鎖該 App。") }
        }
        return true
    }

    fun recoverInterrupted(context: Context) {
        synchronized(lock) {
            if (request != null) return
            val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val id = preferences.getString("id", null) ?: return
            val runIds = runCatching {
                val stored = JSONArray(preferences.getString("runs", "[]"))
                List(stored.length()) { stored.getString(it) }
            }.getOrDefault(emptyList())
            preferences.edit().clear().commit()
            revokeDocument(context, id)
            val preservedInbox = runCatching { JSONObject(DnsSettings(context).inbox).optString("file") }.getOrDefault("")
            val pendingFile = File(backupDirectory(context), "dns-$id.rbk")
            if (preservedInbox == pendingFile.absolutePath) return
            if (runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)) {
                pendingFile.delete()
            }
            handler.post { DnsAutomation.onExportFailed(context.applicationContext, runIds,
                "上次 DNS 匯出被中斷，私有備份已清除；請確認 RethinkDNS VPN 仍運作後重試。") }
        }
    }

    fun cancel(context: Context, message: String) {
        val pending = synchronized(lock) {
            val active = request ?: return
            request = null
            stopWriter?.invoke()
            stopWriter = null
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().commit()
            revokeDocument(context, active.id)
            File(backupDirectory(context), active.filename).delete()
            active
        }
        handler.post {
            service.get()?.end()
            notifyRoots(context)
            DnsAutomation.onExportFailed(context.applicationContext, pending.runIds, message)
        }
    }

    internal fun pending(): DnsExportRequest? = synchronized(lock) { request?.takeIf {
        SystemClock.elapsedRealtime() < it.expiresElapsed && System.currentTimeMillis() < it.expiresAt
    } }

    internal fun backupDirectory(context: Context): File = File(context.filesDir, "dns_backup_inbox")

    internal fun registerWriter(id: String, close: () -> Unit) = synchronized(lock) {
        check(request?.id == id) { "Export expired" }
        stopWriter = close
    }

    internal fun archiveClosed(context: Context, id: String, success: Boolean) {
        handler.post {
            synchronized(lock) {
                val pending = request?.takeIf { it.id == id } ?: return@post
                stopWriter = null
                if (!success) {
                    cancel(context, "RethinkDNS 備份未完整寫入；請確認 VPN 已恢復後重試。")
                    return@post
                }
                pending.archiveReady = true
            }
            service.get()?.inspectSoon()
        }
    }

    internal fun complete(context: Context) {
        val pending = synchronized(lock) {
            pending()?.takeIf { it.archiveReady && it.backupSucceeded } ?: return
        }
        DnsAutomation.onBackupReady(context.applicationContext, File(backupDirectory(context), pending.filename), pending.runIds)
        synchronized(lock) {
            if (request?.id != pending.id) return
            request = null
            stopWriter = null
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().commit()
            revokeDocument(context, pending.id)
        }
        service.get()?.end()
        notifyRoots(context)
    }

    internal fun attach(attached: DnsExportAccessibilityService) { service = WeakReference(attached) }

    internal fun detach(detached: DnsExportAccessibilityService) {
        if (service.get() === detached) service.clear()
    }

    internal fun isLocked(context: Context): Boolean = context.getSystemService(KeyguardManager::class.java).isKeyguardLocked

    internal fun hasVpn(context: Context): Boolean {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        return connectivity.allNetworks.any { connectivity.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }
    }

    internal fun notifyRoots(context: Context) {
        context.contentResolver.notifyChange(android.provider.DocumentsContract.buildRootsUri("${context.packageName}.dnsbackup"), null)
    }

    private fun revokeDocument(context: Context, id: String) {
        runCatching {
            context.revokeUriPermission(android.provider.DocumentsContract.buildDocumentUri("${context.packageName}.dnsbackup", id),
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
    }
}

class DnsExportAccessibilityService : AccessibilityService() {
    private enum class Stage { HOME, NAVIGATE, CONFIRM, DESTINATION, WRITING, VERIFY }
    private val handler = Handler(Looper.getMainLooper())
    private var stage = Stage.HOME
        set(value) {
            field = value
            if (DnsExportBridge.isActive()) DnsSettings(this).captureStatus(when (value) {
                Stage.HOME -> "DNS 匯出：確認 RethinkDNS 正在執行"
                Stage.NAVIGATE -> "DNS 匯出：尋找備份入口"
                Stage.CONFIRM -> "DNS 匯出：確認備份對話框"
                Stage.DESTINATION -> "DNS 匯出：選擇專用私有接收位置"
                Stage.WRITING -> "DNS 匯出：接收備份並等待完成通知"
                Stage.VERIFY -> "DNS 匯出：確認 RethinkDNS VPN 已恢復"
            })
        }
    private var inspectionScheduled = false
    private var unknownSince = 0L
    private var nextAction = 0L
    private var ownDestinationSelected = false
    private var filenameEntered = false
    private var drawerRequested = false
    private var backCount = 0
    private var overlay: LinearLayout? = null
    private val uiPackages = setOf(DnsExportBridge.RETHINK_PACKAGE, "com.google.android.documentsui", "com.android.documentsui")
    private val deadline = Runnable {
        if (DnsExportBridge.isActive()) fail("DNS 匯出逾時；請確認 RethinkDNS VPN 已恢復後重試。")
    }
    private val inspect = object : Runnable {
        override fun run() {
            inspectionScheduled = false
            inspectScreen()
            if (DnsExportBridge.isActive()) scheduleInspection(500)
        }
    }

    override fun onServiceConnected() {
        DnsExportBridge.attach(this)
        DnsExportBridge.recoverInterrupted(this)
        DnsAutomation.schedule(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!DnsExportBridge.isActive() || event == null) return
        if (event.packageName?.toString() == DnsExportBridge.RETHINK_PACKAGE &&
            event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED && stage == Stage.WRITING) {
            val success = rethinkString("brbs_backup_complete_toast")
            if (success != null && event.text.any { it.toString() == success }) {
                synchronized(DnsExportBridge.lock) { DnsExportBridge.pending()?.backupSucceeded = true }
            }
        }
        inspectSoon()
    }

    override fun onInterrupt() { DnsExportBridge.cancel(this, "DNS 匯出無障礙服務被中斷，請確認 RethinkDNS VPN 狀態。") }

    override fun onDestroy() {
        DnsExportBridge.cancel(this, "DNS 匯出服務已停止，請確認 RethinkDNS VPN 狀態。")
        DnsExportBridge.detach(this)
        end()
        super.onDestroy()
    }

    internal fun begin() {
        end()
        stage = Stage.HOME
        unknownSince = 0L
        nextAction = SystemClock.elapsedRealtime() + 1000
        ownDestinationSelected = false
        filenameEntered = false
        drawerRequested = false
        backCount = 0
        showOverlay()
        DnsExportBridge.notifyRoots(this)
        handler.postDelayed(deadline, 120000)
        scheduleInspection(0)
    }

    internal fun end() {
        handler.removeCallbacksAndMessages(null)
        inspectionScheduled = false
        overlay?.let { runCatching { getSystemService(WindowManager::class.java).removeView(it) } }
        overlay = null
    }

    internal fun inspectSoon() {
        scheduleInspection(300)
    }

    private fun scheduleInspection(delayMillis: Long) {
        if (!inspectionScheduled) {
            inspectionScheduled = true
            handler.postDelayed(inspect, delayMillis)
        }
    }

    private fun inspectScreen() {
        val pending = DnsExportBridge.pending()
        if (pending == null) {
            if (DnsExportBridge.isActive()) fail("DNS 匯出逾時；請確認 RethinkDNS VPN 已恢復後重試。")
            return
        }
        if (DnsExportBridge.isLocked(this) || SequenceService.instance != null) {
            fail("手機已鎖定或新流程開始，已停止自動操作；請確認 RethinkDNS VPN 狀態。")
            return
        }
        if (stage == Stage.WRITING && pending.archiveReady && pending.backupSucceeded) {
            stage = Stage.VERIFY
            backCount = 0
        }
        if (SystemClock.elapsedRealtime() < nextAction) return
        val root = activeApplicationRoot() ?: return
        val packageName = root.packageName?.toString()
        if (packageName !in uiPackages) {
            unknown("畫面已離開 RethinkDNS／檔案選擇器，停止自動操作。")
            return
        }
        when (stage) {
            Stage.HOME -> home(root, false)
            Stage.NAVIGATE -> navigate(root)
            Stage.CONFIRM -> confirm(root)
            Stage.DESTINATION -> destination(root, pending)
            Stage.WRITING -> {
                val failureTitle = rethinkString("brbs_backup_dialog_failure_title")
                if (failureTitle != null && allNodes(root).any { it.text?.toString() == failureTitle }) {
                    fail("RethinkDNS 回報備份失敗；請確認 VPN 已恢復後重試。")
                }
            }
            Stage.VERIFY -> home(root, true)
        }
    }

    private fun home(root: AccessibilityNodeInfo, verifying: Boolean) {
        if (root.packageName?.toString() != DnsExportBridge.RETHINK_PACKAGE) {
            unknown("無法驗證 RethinkDNS 主畫面，請確認 VPN 仍在執行。")
            return
        }
        val runningButton = node(root, rethinkId("fhs_dns_on_off_btn"))
        if (runningButton != null) {
            if (runningButton.text?.toString() !in setOf("停止", "Stop", "STOP") || !DnsExportBridge.hasVpn(this)) {
                if (verifying) unknown("未能確認 RethinkDNS VPN 已恢復；請手動檢查並重試。")
                else fail("RethinkDNS 尚未運作，未執行備份；請先啟動 DNS 記錄。")
                return
            }
            if (verifying) {
                DnsExportBridge.complete(this)
                return
            }
            val settings = node(root, rethinkId("configureFragment"))
            if (settings != null && click(settings)) stage = Stage.NAVIGATE
            else unknown("找不到 RethinkDNS 設定分頁，已停止自動操作。")
            return
        }
        val homeTab = node(root, rethinkId("homeScreenFragment"))
        if (homeTab != null && click(homeTab)) return
        if (node(root, rethinkId("brbs_title")) != null || node(root, rethinkId("settings_activity_import_export_rl")) != null) {
            if (backCount < 4 && performGlobalAction(GLOBAL_ACTION_BACK)) {
                backCount++
                acted()
                return
            }
        }
        unknown("無法安全返回 RethinkDNS 主畫面，請先開啟主畫面後重試。")
    }

    private fun navigate(root: AccessibilityNodeInfo) {
        if (root.packageName?.toString() != DnsExportBridge.RETHINK_PACKAGE) {
            unknown("RethinkDNS 未顯示可辨識畫面，請先開啟其主畫面後重試。")
            return
        }
        if (!DnsExportBridge.hasVpn(this)) {
            fail("未偵測到 VPN，未執行備份；請先確認 RethinkDNS 正在記錄 DNS。")
            return
        }
        val backup = node(root, rethinkId("brbs_backup"))
        if (backup != null && node(root, rethinkId("brbs_title"))?.text?.toString() == rethinkString("brbs_title")) {
            if (click(backup)) stage = Stage.CONFIRM
            return
        }
        for (id in listOf("settings_activity_import_export_rl", "fs_others_card", "configureFragment")) {
            val target = node(root, rethinkId(id)) ?: continue
            click(target)
            return
        }
        unknown("無法辨識 RethinkDNS 備份入口，請先開啟 RethinkDNS 設定頁後重試。")
    }

    private fun confirm(root: AccessibilityNodeInfo) {
        if (root.packageName?.toString() != DnsExportBridge.RETHINK_PACKAGE) return
        val title = rethinkString("brbs_backup_dialog_title") ?: return
        val message = rethinkString("brbs_backup_dialog_message") ?: return
        if (allNodes(root).any { it.text?.toString() == title } && node(root, "android:id/message")?.text?.toString() == message) {
            val positive = node(root, "android:id/button1")
            if (positive != null && positive.text?.toString() == rethinkString("brbs_backup_dialog_positive") && click(positive)) stage = Stage.DESTINATION
        } else unknown("出現未預期的 RethinkDNS 對話框，未按下任何確認。")
    }

    private fun destination(root: AccessibilityNodeInfo, pending: DnsExportRequest) {
        val documentPackage = root.packageName?.toString() ?: return
        if (documentPackage !in setOf("com.google.android.documentsui", "com.android.documentsui")) return
        val rootEntry = allNodes(root).firstOrNull {
            it.viewIdResourceName == "android:id/title" && it.text?.toString() == DnsExportBridge.ROOT_TITLE && it.className?.toString() != "android.widget.EditText"
        }
        if (rootEntry != null && !ownDestinationSelected) {
            if (click(rootEntry)) {
                ownDestinationSelected = true
                drawerRequested = false
            }
            return
        }
        val breadcrumb = allNodes(root).any {
            it.viewIdResourceName in setOf("$documentPackage:id/breadcrumb_text", "$documentPackage:id/toolbar_title") && it.text?.toString() == DnsExportBridge.ROOT_TITLE
        }
        if (!ownDestinationSelected || !breadcrumb) {
            val toolbar = node(root, "$documentPackage:id/toolbar")
            val drawer = toolbar?.let { allNodes(it) }?.firstOrNull {
                it.className?.toString() == "android.widget.ImageButton" && it.contentDescription?.toString() in setOf("顯示根目錄", "Show roots")
            }
            if (!drawerRequested && drawer != null && click(drawer)) {
                drawerRequested = true
                return
            }
            unknown("檔案選擇器找不到專用 DNS 接收位置，未儲存到其他資料夾。")
            return
        }
        val filename = allNodes(root).singleOrNull { it.viewIdResourceName == "android:id/title" && it.className?.toString() == "android.widget.EditText" }
        if (filename == null) {
            unknown("無法確認備份檔名欄位，已避免儲存到錯誤位置。")
            return
        }
        if (filename.text?.toString() != pending.filename) {
            if (filenameEntered) {
                unknown("備份檔名已改變，未自動覆寫其他檔案。")
                return
            }
            val arguments = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, pending.filename) }
            if (filename.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)) {
                filenameEntered = true
                acted()
            }
            return
        }
        val save = node(root, "android:id/button1")
        if (save != null && save.text?.toString() in setOf("儲存", "Save", "SAVE") && click(save)) stage = Stage.WRITING
    }

    private fun click(target: AccessibilityNodeInfo): Boolean {
        var clickable: AccessibilityNodeInfo? = target
        repeat(4) {
            val candidate = clickable ?: return false
            if (candidate.isClickable && candidate.isEnabled && candidate.isVisibleToUser) {
                if (candidate.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    acted()
                    return true
                }
                return false
            }
            clickable = candidate.parent
        }
        return false
    }

    private fun acted() { unknownSince = 0L; nextAction = SystemClock.elapsedRealtime() + 700 }

    private fun unknown(message: String) {
        if (unknownSince == 0L) unknownSince = SystemClock.elapsedRealtime()
        if (SystemClock.elapsedRealtime() - unknownSince > 5000) fail(message)
    }

    private fun fail(message: String) { DnsExportBridge.cancel(this, message) }

    private fun showOverlay() {
        val density = resources.displayMetrics.density
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((10 * density).toInt(), (4 * density).toInt(), (4 * density).toInt(), (4 * density).toInt())
            background = GradientDrawable().apply { setColor(Color.rgb(23, 48, 49)); cornerRadius = 14 * density }
        }
        panel.addView(TextView(this).apply {
            text = "正在匯出 DNS\n請暫勿切換畫面"
            textSize = 12f
            setTextColor(Color.WHITE)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        panel.addView(Button(this).apply {
            text = "停止"
            textSize = 12f
            setOnClickListener { fail("已由使用者停止 DNS 匯出；請確認 RethinkDNS VPN 仍在執行。") }
        }, LinearLayout.LayoutParams((68 * density).toInt(), (48 * density).toInt()))
        getSystemService(WindowManager::class.java).addView(panel, WindowManager.LayoutParams(
            (240 * density).toInt(), -2, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.END; y = (110 * density).toInt(); x = (8 * density).toInt() })
        overlay = panel
    }

    private fun node(root: AccessibilityNodeInfo, id: String): AccessibilityNodeInfo? = root.findAccessibilityNodeInfosByViewId(id).firstOrNull { it.isVisibleToUser }

    private fun activeApplicationRoot(): AccessibilityNodeInfo? {
        val activeRoot = rootInActiveWindow ?: return null
        if (activeRoot.packageName?.toString() != packageName) return activeRoot
        val visibleWindows = windows
        if (visibleWindows.none { it.id == activeRoot.windowId && it.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY }) return activeRoot
        return visibleWindows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isFocused }
            ?.root?.takeIf { it.packageName?.toString() in uiPackages } ?: activeRoot
    }

    private fun rethinkId(name: String) = "${DnsExportBridge.RETHINK_PACKAGE}:id/$name"

    private fun rethinkString(name: String): String? = runCatching {
        val resources = packageManager.getResourcesForApplication(DnsExportBridge.RETHINK_PACKAGE)
        val id = resources.getIdentifier(name, "string", DnsExportBridge.RETHINK_PACKAGE)
        if (id == 0) null else resources.getString(id)
    }.getOrNull()

    private fun allNodes(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val found = ArrayList<AccessibilityNodeInfo>()
        val pending = java.util.ArrayDeque<AccessibilityNodeInfo>()
        pending.add(root)
        while (pending.isNotEmpty() && found.size < 600) {
            val current = pending.removeFirst()
            found.add(current)
            for (index in 0 until current.childCount) current.getChild(index)?.let(pending::add)
        }
        return found
    }
}
