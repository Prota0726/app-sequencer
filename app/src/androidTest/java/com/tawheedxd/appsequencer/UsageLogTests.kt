package com.tawheedxd.appsequencer

import android.content.Context
import android.content.ContextWrapper
import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import java.util.UUID

object UsageLogTests {
    fun tests(context: Context): List<Pair<String, () -> Unit>> = listOf(
        "usageEventsSurviveReopeningWithExactFields" to {
            withStore(context) { store, name ->
                val manual = event("manual", 1000)
                val scheduled = event("scheduled", 2000).copy(source = "scheduled", scheduledAt = BASE_TIME + 1500,
                    stepIndex = 2, stepCount = 3, result = "launch_failed", error = "測試例外：\"無法開啟\"")
                store.record(manual)
                store.record(scheduled)
                check(UsageLogStore(context, name).pending() == listOf(manual, scheduled))
                check(store.recent() == listOf(UsageLogEntry(scheduled, false), UsageLogEntry(manual, false)))
                check(manual.toJson().has("scheduledAt") && manual.toJson().isNull("scheduledAt"))
                check(manual.toJson().getString("error") == "")
            }
        },
        "usageDuplicateIdsAreIdempotentButRepeatedLaunchesRemain" to {
            withStore(context) { store, _ ->
                val first = event("first", 1000)
                val second = first.copy(eventId = "second", occurredAt = BASE_TIME + 2000)
                store.record(first)
                store.record(first)
                store.record(second)
                check(store.pending() == listOf(first, second))
                check(store.pendingCount() == 2)
            }
        },
        "usageAcknowledgementRetainsLocalHistoryAndOtherPendingEvents" to {
            withStore(context) { store, name ->
                val first = event("first", 1000)
                val second = event("second", 2000)
                store.record(first)
                store.record(second)
                store.acknowledge(listOf(first.eventId, "unknown"))
                check(UsageLogStore(context, name).pending() == listOf(second))
                check(store.pendingCount() == 1)
                check(store.recent() == listOf(UsageLogEntry(second, false), UsageLogEntry(first, true)))
                store.record(first)
                check(store.pendingCount() == 1)
            }
        },
        "usageTrimsOnlyUploadedHistoryToOneThousand" to {
            withStore(context) { store, _ ->
                val pending = event("pending", 1)
                store.record(pending)
                val uploaded = List(1002) { index -> event("uploaded:$index", index.toLong() + 2) }
                uploaded.forEach { store.record(it) }
                store.acknowledge(uploaded.map { it.eventId })
                val history = store.recent(2000)
                check(history.size == 1001)
                check(history.count { it.uploaded } == 1000)
                check(history.none { it.event.eventId in setOf("uploaded:0", "uploaded:1") })
                check(store.pending() == listOf(pending))
            }
        },
        "usageSyncEndpointAcceptsOnlyGoogleDeploymentUrls" to {
            check(UsageSync.validateEndpoint(ENDPOINT))
            listOf(
                "http://script.google.com/macros/s/deployment/exec",
                "https://script.google.com.example.com/macros/s/deployment/exec",
                "https://someone@script.google.com/macros/s/deployment/exec",
                "https://script.google.com:444/macros/s/deployment/exec",
                "$ENDPOINT?token=example", "$ENDPOINT#fragment",
                "https://script.google.com/macros/s/deployment/dev", "not a url"
            ).forEach { check(!UsageSync.validateEndpoint(it)) }
        },
        "usageEventsMatchServerTimestampIdentifierAndTextConstraints" to {
            val valid = event("valid", 1000)
            val earliest = 946684800000L
            val latest = 4102444800000L
            check(valid.copy(occurredAt = earliest, scheduledAt = earliest).occurredAt == earliest)
            check(valid.copy(occurredAt = latest - 1, scheduledAt = latest - 1).scheduledAt == latest - 1)
            listOf(earliest - 1, latest).forEach { time ->
                check(runCatching { valid.copy(occurredAt = time) }.isFailure)
                check(runCatching { valid.copy(scheduledAt = time) }.isFailure)
            }
            listOf("-event", ".event", ":event", "_event", "a".repeat(129), "event\u0000").forEach { id ->
                check(runCatching { valid.copy(eventId = id) }.isFailure)
                check(runCatching { valid.copy(runId = id) }.isFailure)
            }
            check(valid.copy(eventId = "A" + "_".repeat(127)).eventId.length == 128)
            check(runCatching { valid.copy(appName = "App\u0000") }.isFailure)
            check(runCatching { valid.copy(packageName = "example\u0000") }.isFailure)
            check(runCatching { valid.copy(device = "Device\u0000") }.isFailure)
            check(runCatching { valid.copy(error = "Error\u0000") }.isFailure)
        },
        "usageSyncSettingsRejectShortEnabledTokensWithoutChangingSavedSettings" to {
            val preferenceName = "usage_sync_test_${UUID.randomUUID()}"
            val testContext = object : ContextWrapper(context) {
                override fun getApplicationContext(): Context = this
                override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences(preferenceName, mode)
            }
            try {
                val settings = UsageSyncSettings(testContext)
                check(runCatching { settings.save(ENDPOINT, "short", true) }.isFailure)
                check(!settings.enabled && settings.endpoint.isEmpty())
                val token = "test-only-token".repeat(4)
                settings.save(ENDPOINT, token, true)
                check(settings.enabled && settings.endpoint == ENDPOINT && settings.token == token)
                check(runCatching { settings.save(ENDPOINT, "x".repeat(31), true) }.isFailure)
                check(settings.enabled && settings.token == token)
                check(runCatching { settings.save(ENDPOINT, "x".repeat(257), true) }.isFailure)
                check(settings.enabled && settings.token == token)
                settings.save(ENDPOINT, "x".repeat(256), true)
                check(settings.token.length == 256)
                settings.save("", "", false)
                check(!settings.enabled)
            } finally { context.getSharedPreferences(preferenceName, Context.MODE_PRIVATE).edit().clear().commit() }
        },
        "usageSyncAcknowledgesOnlyConfirmedBatchIdsForTheFixedSheet" to {
            val first = event("first", 1000)
            val second = event("second", 2000)
            val events = listOf(first, second)
            val response = acknowledgement(listOf("first", "second"))
            check(UsageUploadProtocol.accepted(response.toString(), events) == listOf("first", "second"))
            check(UsageUploadProtocol.accepted(acknowledgement(listOf("first")).toString(), events) == listOf("first"))
            listOf(
                acknowledgement(listOf("unknown")),
                acknowledgement(listOf("first", "first")),
                acknowledgement(listOf("first")).put("spreadsheetId", "another-sheet"),
                acknowledgement(listOf("first")).put("sheetName", "DNS紀錄"),
                acknowledgement(listOf("first")).put("ok", false),
                acknowledgement(listOf("first")).put("ok", "true"),
                acknowledgement(listOf("first")).put("acceptedEventIds", JSONArray().put(123))
            ).forEach { check(runCatching { UsageUploadProtocol.accepted(it.toString(), events) }.isFailure) }
            check(runCatching { UsageUploadProtocol.accepted("<html>Sign in</html>", events) }.isFailure)
        },
        "usageSyncRejectsUntrustedAndBodyPreservingRedirects" to {
            val endpoint = URL(ENDPOINT)
            val target = "https://script.googleusercontent.com/macros/echo?user_content_key=example"
            check(UsageUploadProtocol.redirect(endpoint, 302, target).toString() == target)
            check(UsageUploadProtocol.redirect(endpoint, 303, target).toString() == target)
            listOf(301, 307, 308).forEach { status ->
                check(runCatching { UsageUploadProtocol.redirect(endpoint, status, target) }.isFailure)
            }
            listOf(
                "https://example.com/macros/echo?key=example",
                "http://script.googleusercontent.com/macros/echo?key=example",
                "https://script.googleusercontent.com.example.com/macros/echo?key=example",
                "https://someone@script.googleusercontent.com/macros/echo?key=example",
                "https://script.googleusercontent.com:444/macros/echo?key=example",
                "https://script.googleusercontent.com/macros/echo?key=example#fragment",
                "https://script.googleusercontent.com/other?key=example", ENDPOINT
            ).forEach { check(runCatching { UsageUploadProtocol.redirect(endpoint, 302, it) }.isFailure) }
            check(runCatching { UsageUploadProtocol.redirect(URL(target), 302, target) }.isFailure)
        },
        "usageRequestMatchesServerContractAndFailedResponsePreservesQueue" to {
            withStore(context) { store, _ ->
                val event = event("request", 1000)
                store.record(event)
                val request = JSONObject(String(UsageUploadProtocol.request("test-only-token", listOf(event)), Charsets.UTF_8))
                check(request.getString("spreadsheetId") == UsageSync.SPREADSHEET_ID)
                check(request.getString("token") == "test-only-token")
                check(UsageEvent.fromJson(request.getJSONArray("events").getJSONObject(0)) == event)
                val response = "{\"ok\":false,\"error\":\"auth_failed\",\"retryable\":false}"
                val failure = runCatching { UsageUploadProtocol.accepted(response, store.pending()) }.exceptionOrNull()
                check(failure is UsageUploadException && !failure.retryable)
                check(failure.message?.contains("auth_failed") == true)
                check(store.pending() == listOf(event))
                check(!store.recent().single().uploaded)
            }
        },
        "usageLargeUtf8BatchShrinksWithoutDroppingPendingEvents" to {
            withStore(context) { store, _ ->
                val events = List(50) { index -> event("large:$index", index.toLong() + 1).copy(
                    appName = "應".repeat(128), error = "錯".repeat(2000), result = "launch_failed") }
                events.forEach { store.record(it) }
                val token = "test-only-token".repeat(4)
                check(UsageUploadProtocol.request(token, events).size > UsageUploadProtocol.MAX_REQUEST_BYTES)
                val batch = UsageUploadProtocol.batch(token, store.pending())
                check(batch.events.size in 1 until events.size)
                check(batch.payload.size <= UsageUploadProtocol.MAX_REQUEST_BYTES)
                check(batch.events == events.take(batch.events.size))
                check(store.pendingCount() == events.size)
                store.acknowledge(batch.events.map { it.eventId })
                check(store.pending() == events.drop(batch.events.size))
                val oversizedToken = "x".repeat(UsageUploadProtocol.MAX_REQUEST_BYTES)
                check(runCatching { UsageUploadProtocol.batch(oversizedToken, store.pending()) }.isFailure)
                check(store.pendingCount() == events.size - batch.events.size)
            }
        }
    )

    private const val ENDPOINT = "https://script.google.com/macros/s/test-deployment/exec"
    private const val BASE_TIME = 1767225600000L

    private fun event(id: String, time: Long): UsageEvent = UsageEvent(
        appName = "測試 App \"示例\"", packageName = "example.test.app", eventId = id,
        occurredAt = BASE_TIME + time, runId = "test-run", device = "Test device"
    )

    private fun acknowledgement(ids: List<String>): JSONObject = JSONObject().apply {
        put("ok", true)
        put("spreadsheetId", UsageSync.SPREADSHEET_ID)
        put("sheetName", UsageSync.SHEET_NAME)
        put("acceptedEventIds", JSONArray(ids))
    }

    private fun withStore(context: Context, action: (UsageLogStore, String) -> Unit) {
        val name = "usage_test_${UUID.randomUUID()}.db"
        try { action(UsageLogStore(context, name), name) }
        finally { context.deleteDatabase(name) }
    }
}
