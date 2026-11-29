package com.tawheedxd.appsequencer

import android.content.Context
import android.content.ComponentName
import android.content.ContentResolver
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import org.json.JSONObject
import java.io.File
import java.util.UUID

object ManualDnsSessionTests {
    private const val BASE_TIME = 1767225600000L

    fun tests(context: Context): List<Pair<String, () -> Unit>> = listOf(
        "manualDnsStartPersistsSessionWithoutCreatingExportableWindow" to {
            withStore(context) { store, _ ->
                check(store.activeManualSession() == null)
                val runId = UUID.randomUUID().toString()
                val session = store.startManualSession(BASE_TIME, runId)
                check(session == ManualDnsSession(runId, BASE_TIME))
                check(store.activeManualSession() == session)
                check(store.window(runId) == null && store.recentWindows().isEmpty())
                check(store.pendingWindows(DNS_MAX_TIME - 1).isEmpty() && store.nextWindowTime() == null)
                check(store.pendingEventCount() == 0)
            }
        },
        "manualDnsSessionSurvivesStoreRecreationUntilExplicitFinish" to {
            withStore(context) { store, name ->
                val session = store.startManualSession(BASE_TIME)
                val reopened = DnsCaptureStore(context, name)
                check(reopened.activeManualSession() == session)
                val window = reopened.finishManualSession(session.runId, BASE_TIME + 1234)
                check(window == DnsWindow(session.runId, BASE_TIME, BASE_TIME + 1234))
                check(store.activeManualSession() == null)
                check(DnsCaptureStore(context, name).window(session.runId) == window)
            }
        },
        "manualDnsFinishPreservesExactHalfOpenBoundsWithoutSixtySecondTail" to {
            withStore(context) { store, _ ->
                listOf(1L, 59000L, 61000L, 172800000L).forEachIndexed { index, duration ->
                    val startedAt = BASE_TIME + index * 200000000L
                    val endedAt = startedAt + duration
                    val session = store.startManualSession(startedAt)
                    val window = store.finishManualSession(session.runId, endedAt)
                    check(window.startedAt == startedAt && window.endedAt == endedAt)
                    check(store.pendingWindows(endedAt - 1).none { it.runId == session.runId })
                    check(store.pendingWindows(endedAt).any { it == window })
                    check(event(store, window, startedAt).data.getLong("time") == startedAt)
                    check(event(store, window, endedAt - 1).data.getLong("time") == endedAt - 1)
                    check(runCatching { event(store, window, startedAt - 1) }.isFailure)
                    check(runCatching { event(store, window, endedAt) }.isFailure)
                }
            }
        },
        "manualDnsDuplicateStartNeverOverwritesActiveSession" to {
            withStore(context) { store, name ->
                val session = store.startManualSession(BASE_TIME)
                listOf(session.runId, UUID.randomUUID().toString()).forEach { runId ->
                    check(runCatching { store.startManualSession(BASE_TIME + 1000, runId) }.isFailure)
                    check(store.activeManualSession() == session)
                    check(DnsCaptureStore(context, name).activeManualSession() == session)
                    check(store.recentWindows().isEmpty())
                }
            }
        },
        "manualDnsInvalidFinishPreservesActiveSessionAndCreatesNoWindow" to {
            withStore(context) { store, name ->
                val session = store.startManualSession(BASE_TIME)
                listOf(BASE_TIME - 1, BASE_TIME, DNS_MIN_TIME - 1, DNS_MAX_TIME).forEach { endedAt ->
                    check(runCatching { store.finishManualSession(session.runId, endedAt) }.isFailure)
                    check(store.activeManualSession() == session && store.window(session.runId) == null)
                    check(DnsCaptureStore(context, name).activeManualSession() == session)
                }
                check(store.finishManualSession(session.runId, BASE_TIME + 1).endedAt == BASE_TIME + 1)
                check(store.activeManualSession() == null)
            }
        },
        "manualDnsStaleFinishAndCancelCannotClearNewerActiveSession" to {
            withStore(context) { store, _ ->
                val previous = store.startManualSession(BASE_TIME)
                check(store.cancelManualSession(previous.runId))
                val current = store.startManualSession(BASE_TIME + 1000)
                check(runCatching { store.finishManualSession(previous.runId, BASE_TIME + 2000) }.isFailure)
                check(!store.cancelManualSession(previous.runId))
                check(store.activeManualSession() == current)
                check(store.window(previous.runId) == null && store.window(current.runId) == null)
            }
        },
        "manualDnsRepeatedFinishReturnsOriginalWindowWithoutTouchingNewSession" to {
            withStore(context) { store, name ->
                val previous = store.startManualSession(BASE_TIME)
                val original = store.finishManualSession(previous.runId, BASE_TIME + 1000)
                check(store.finishManualSession(previous.runId, BASE_TIME + 2000) == original)
                val current = store.startManualSession(BASE_TIME + 3000)
                check(DnsCaptureStore(context, name).finishManualSession(previous.runId, BASE_TIME + 4000) == original)
                check(store.activeManualSession() == current)
                check(store.recentWindows() == listOf(original) && store.window(current.runId) == null)
            }
        },
        "manualDnsCancellationPreservesOtherWindowsAndUnsentEvents" to {
            withStore(context) { store, name ->
                val priorRunId = UUID.randomUUID().toString()
                store.addWindow(priorRunId, BASE_TIME, BASE_TIME + 1000)
                val priorWindow = checkNotNull(store.window(priorRunId))
                val pending = event(store, priorWindow, BASE_TIME + 500)
                store.importEvents(priorRunId, listOf(pending))
                val waitingRunId = UUID.randomUUID().toString()
                store.addWindow(waitingRunId, BASE_TIME + 2000, BASE_TIME + 3000)
                val windows = store.recentWindows()
                val session = store.startManualSession(BASE_TIME + 4000)
                check(!store.cancelManualSession(UUID.randomUUID().toString()))
                check(store.activeManualSession() == session)
                check(store.cancelManualSession(session.runId))
                check(!store.cancelManualSession(session.runId) && store.activeManualSession() == null)
                check(store.recentWindows() == windows && store.window(session.runId) == null)
                check(store.pendingEventCount() == 1 && store.pendingEvents().single().eventId == pending.eventId)
                check(DnsCaptureStore(context, name).recentWindows() == windows)
            }
        },
        "manualDnsLifecycleKeepsInstallationAndEventIdentitiesStable" to {
            withStore(context) { store, name ->
                val installationId = store.installationId
                val data = row(BASE_TIME + 500)
                val eventId = store.eventId(data)
                val first = store.startManualSession(BASE_TIME)
                store.finishManualSession(first.runId, BASE_TIME + 1000)
                val second = store.startManualSession(BASE_TIME + 2000)
                store.cancelManualSession(second.runId)
                val reopened = DnsCaptureStore(context, name)
                check(store.installationId == installationId && reopened.installationId == installationId)
                check(store.eventId(data) == eventId && reopened.eventId(data) == eventId)
                check(store.pendingEventCount() == 0)
            }
        },
        "manualDnsConflictingWindowFailureRetainsSessionAndOriginalWindow" to {
            withStore(context) { store, name ->
                val session = store.startManualSession(BASE_TIME)
                store.addWindow(session.runId, BASE_TIME, BASE_TIME + 1000)
                val original = checkNotNull(store.window(session.runId))
                check(runCatching { store.finishManualSession(session.runId, BASE_TIME + 2000) }.isFailure)
                check(store.activeManualSession() == session && store.window(session.runId) == original)
                check(DnsCaptureStore(context, name).activeManualSession() == session)
                check(store.finishManualSession(session.runId, original.endedAt) == original)
                check(store.activeManualSession() == null)
            }
        },
        "manualDnsWindowInsertFailureRollsBackAndCanBeRetried" to {
            withStore(context) { store, name ->
                val session = store.startManualSession(BASE_TIME)
                database(context, name) { database ->
                    database.execSQL("CREATE TRIGGER reject_manual_window BEFORE INSERT ON dns_windows " +
                        "BEGIN SELECT RAISE(ABORT, 'Synthetic window failure'); END")
                }
                check(runCatching { store.finishManualSession(session.runId, BASE_TIME + 1000) }.isFailure)
                check(store.activeManualSession() == session && store.window(session.runId) == null)
                check(DnsCaptureStore(context, name).activeManualSession() == session)
                database(context, name) { database -> database.execSQL("DROP TRIGGER reject_manual_window") }
                check(store.finishManualSession(session.runId, BASE_TIME + 1000) ==
                    DnsWindow(session.runId, BASE_TIME, BASE_TIME + 1000))
                check(store.activeManualSession() == null)
            }
        },
        "manualDnsInvalidStartAndCompletedRunIdCannotCreateOrReplaceSession" to {
            withStore(context) { store, _ ->
                listOf(DNS_MIN_TIME - 1, DNS_MAX_TIME).forEach { startedAt ->
                    check(runCatching { store.startManualSession(startedAt) }.isFailure)
                    check(store.activeManualSession() == null)
                }
                check(runCatching { store.startManualSession(BASE_TIME, "not-a-uuid") }.isFailure)
                val completed = store.startManualSession(BASE_TIME)
                store.finishManualSession(completed.runId, BASE_TIME + 1000)
                check(runCatching { store.startManualSession(BASE_TIME + 2000, completed.runId) }.isFailure)
                check(store.activeManualSession() == null)
                val current = store.startManualSession(BASE_TIME + 3000)
                check(runCatching { store.startManualSession(BASE_TIME + 4000, completed.runId) }.isFailure)
                check(store.activeManualSession() == current)
            }
        },
        "manualDnsActiveSessionBlocksAppLaunchAndExportBeforeSystemInteractions" to {
            withStore(context) { store, name ->
                val isolatedContext = IsolatedControlContext(context, name)
                try {
                    check(SequenceService.instance == null && !DnsExportBridge.isActive())
                    val settings = DnsSettings(isolatedContext)
                    settings.setEnabled(true)
                    val priorRunId = UUID.randomUUID().toString()
                    store.addWindow(priorRunId, BASE_TIME, BASE_TIME + 1000)
                    val originalWindows = store.recentWindows()
                    val session = store.startManualSession(BASE_TIME + 2000)
                    val sequence = Sequence(listOf(LaunchStep("example.synthetic", "Synthetic app", 1)), 0, 0)
                    val failure = SequenceService.launch(isolatedContext, sequence)
                    check(failure?.contains("手動 DNS") == true)
                    check(!DnsAutomation.beginExport(isolatedContext))
                    check(settings.captureMessage.contains("手動時段"))
                    check(isolatedContext.forbiddenCalls == 0)
                    check(store.activeManualSession() == session && store.recentWindows() == originalWindows)
                } finally {
                    isolatedContext.clearPreferences()
                }
            }
        },
        "manualDnsSupportsExistingVersionOneDatabaseWithoutSchemaOrDataLoss" to {
            val installationId = UUID.randomUUID().toString()
            val priorRunId = UUID.randomUUID().toString()
            val previous = DnsEvent("a".repeat(64), priorRunId, BASE_TIME, BASE_TIME + 1000,
                device = "Synthetic device", capturedAt = BASE_TIME + 2000, data = row(BASE_TIME + 500))
            withStore(context, seed = { name -> createVersionOneDatabase(context, name, installationId, previous) }) { store, name ->
                val oldSchema = schema(context, name)
                check(store.installationId == installationId && store.activeManualSession() == null)
                check(store.pendingEvents().single().toJson().toString() == previous.toJson().toString())
                val priorWindow = checkNotNull(store.window(priorRunId))
                val eventId = store.eventId(previous.data)
                val session = store.startManualSession(BASE_TIME + 3000)
                check(DnsCaptureStore(context, name).activeManualSession() == session)
                store.finishManualSession(session.runId, BASE_TIME + 4000)
                val reopened = DnsCaptureStore(context, name)
                check(reopened.installationId == installationId && reopened.eventId(previous.data) == eventId)
                check(reopened.window(priorRunId) == priorWindow && reopened.pendingEventCount() == 1)
                check(reopened.pendingEvents().single().toJson().toString() == previous.toJson().toString())
                check(schema(context, name) == oldSchema)
                database(context, name) { database -> check(database.version == 1) }
            }
        }
    )

    private fun row(time: Long): JSONObject = JSONObject().apply {
        RethinkDnsSchema.columns.forEach { name -> put(name, if (name in RethinkDnsSchema.numericColumns) 0L else "") }
        put("id", 1L)
        put("uid", -1L)
        put("time", time)
        put("queryStr", "synthetic.example.")
        put("typeName", "A")
        put("ttl", 60L)
    }

    private fun event(store: DnsCaptureStore, window: DnsWindow, time: Long): DnsEvent {
        val data = row(time)
        return DnsEvent(store.eventId(data), window.runId, window.startedAt, window.endedAt,
            device = "Synthetic device", capturedAt = window.endedAt, data = data)
    }

    private fun createVersionOneDatabase(context: Context, name: String, installationId: String, previous: DnsEvent) {
        database(context, name) { database ->
            database.execSQL("CREATE TABLE dns_metadata (name TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL)")
            database.execSQL("CREATE TABLE dns_windows (run_id TEXT PRIMARY KEY NOT NULL, started_at INTEGER NOT NULL, " +
                "ended_at INTEGER NOT NULL, status TEXT NOT NULL, message TEXT NOT NULL, record_count INTEGER NOT NULL)")
            database.execSQL("CREATE INDEX dns_windows_pending ON dns_windows(status, ended_at)")
            database.execSQL("CREATE TABLE dns_events (event_id TEXT PRIMARY KEY NOT NULL, occurred_at INTEGER NOT NULL, " +
                "payload TEXT NOT NULL, uploaded INTEGER NOT NULL CHECK(uploaded IN (0, 1)))")
            database.execSQL("CREATE INDEX dns_events_pending ON dns_events(uploaded, occurred_at)")
            database.execSQL("CREATE TABLE dns_window_events (run_id TEXT NOT NULL, event_id TEXT NOT NULL, PRIMARY KEY(run_id, event_id))")
            database.execSQL("INSERT INTO dns_metadata(name, value) VALUES (?, ?)", arrayOf("installation_id", installationId))
            database.execSQL("INSERT INTO dns_windows VALUES (?, ?, ?, ?, ?, ?)",
                arrayOf<Any>(previous.runId, previous.windowStart, previous.windowEnd, "imported", "", 1))
            database.execSQL("INSERT INTO dns_events VALUES (?, ?, ?, ?)",
                arrayOf<Any>(previous.eventId, previous.data.getLong("time"), previous.toJson().toString(), 0))
            database.execSQL("INSERT INTO dns_window_events VALUES (?, ?)", arrayOf(previous.runId, previous.eventId))
            database.version = 1
        }
    }

    private fun schema(context: Context, name: String): List<String> = database(context, name) { database ->
        database.rawQuery("SELECT type, name, sql FROM sqlite_master ORDER BY type, name", null).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(listOf(cursor.getString(0), cursor.getString(1), cursor.getString(2)).toString())
            }
        }
    }

    private fun <Result> database(context: Context, name: String, action: (SQLiteDatabase) -> Result): Result =
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use(action)

    private class IsolatedControlContext(base: Context, private val databaseName: String) : ContextWrapper(base) {
        private val preferencePrefix = "manual_dns_control_${UUID.randomUUID()}_"
        private val preferenceNames = mutableSetOf<String>()
        var forbiddenCalls = 0
            private set

        override fun getApplicationContext(): Context = this

        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val isolatedName = preferencePrefix + name
            preferenceNames.add(isolatedName)
            return super.getSharedPreferences(isolatedName, mode)
        }

        override fun getDatabasePath(name: String): File = super.getDatabasePath(databaseName)

        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            super.openOrCreateDatabase(databaseName, mode, factory)

        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?,
                                          errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
            super.openOrCreateDatabase(databaseName, mode, factory, errorHandler)

        override fun getSystemService(name: String): Any? = forbidden()
        override fun getPackageManager(): PackageManager = forbidden()
        override fun getContentResolver(): ContentResolver = forbidden()
        override fun startForegroundService(service: Intent): ComponentName? = forbidden()
        override fun startService(service: Intent): ComponentName? = forbidden()
        override fun startActivity(intent: Intent) = forbidden()
        override fun startActivity(intent: Intent, options: Bundle?) = forbidden()

        fun clearPreferences() {
            preferenceNames.forEach { baseContext.deleteSharedPreferences(it) }
        }

        private fun forbidden(): Nothing {
            forbiddenCalls++
            throw AssertionError("手動 DNS 保護必須在存取系統服務、UI 或啟動其他服務前返回")
        }
    }

    private fun withStore(context: Context, seed: (String) -> Unit = {}, action: (DnsCaptureStore, String) -> Unit) {
        val name = "manual_dns_session_test_${UUID.randomUUID()}.db"
        try {
            seed(name)
            action(DnsCaptureStore(context, name), name)
        } finally {
            context.deleteDatabase(name)
        }
    }
}
