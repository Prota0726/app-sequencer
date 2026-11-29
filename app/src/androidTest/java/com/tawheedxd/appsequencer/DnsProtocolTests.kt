package com.tawheedxd.appsequencer

import org.json.JSONArray
import org.json.JSONObject

object DnsProtocolTests {
    fun tests(): List<Pair<String, () -> Unit>> = listOf(
        "dnsPayloadUsesSeparateRouteAndBoundedBatches" to {
            val events = List(70) { event(it) }
            val (batch, payload) = DnsUploadProtocol.batch("test-only-not-a-real-token", events)
            check(batch.size == 50)
            check(payload.size <= UsageUploadProtocol.MAX_REQUEST_BYTES)
            val request = JSONObject(payload.toString(Charsets.UTF_8))
            check(request.getString("kind") == "dns")
            check(request.getString("spreadsheetId") == UsageSync.SPREADSHEET_ID)
            check(request.getJSONArray("events").length() == 50)
            val large = events.take(8).map { it.copy(data = JSONObject(it.data.toString()).put("response", "x".repeat(32768))) }
            val (smallBatch, smallPayload) = DnsUploadProtocol.batch("test-only", large)
            check(smallBatch.size in 1..3)
            check(smallPayload.size <= UsageUploadProtocol.MAX_REQUEST_BYTES)
        },
        "dnsAckRejectsWrongSheetUnknownIdsAndDuplicates" to {
            val events = listOf(event(1), event(2))
            fun response(ids: List<String>, sheet: String = "DNS紀錄") = JSONObject().apply {
                put("ok", true)
                put("spreadsheetId", UsageSync.SPREADSHEET_ID)
                put("sheetName", sheet)
                put("acceptedEventIds", JSONArray(ids))
            }.toString()
            check(DnsUploadProtocol.accepted(response(listOf(events[0].eventId)), events) == listOf(events[0].eventId))
            check(runCatching { DnsUploadProtocol.accepted(response(listOf(events[0].eventId), "APP使用紀錄"), events) }.isFailure)
            check(runCatching { DnsUploadProtocol.accepted(response(listOf(event(3).eventId)), events) }.isFailure)
            check(runCatching { DnsUploadProtocol.accepted(response(List(2) { events[0].eventId }), events) }.isFailure)
        },
        "dnsPermanentServerErrorsDoNotRetryForever" to {
            val result = runCatching { DnsUploadProtocol.accepted("{\"ok\":false,\"error\":\"invalid_event\",\"retryable\":false}", listOf(event(1))) }
            check(result.exceptionOrNull() is UsageUploadException)
            check(!(result.exceptionOrNull() as UsageUploadException).retryable)
        }
    )

    private fun event(index: Int) = DnsEvent(
        eventId = index.toString(16).padStart(64, '0'),
        runId = "d50bb146-2bf2-4715-a808-cd13642b706c",
        windowStart = 1795920000000L,
        windowEnd = 1795920060000L,
        capturedAt = 1795920070000L,
        device = "test-device",
        data = JSONObject().apply {
            RethinkDnsSchema.textLimits.keys.forEach { put(it, "") }
            RethinkDnsSchema.numericColumns.forEach { put(it, 0) }
            put("id", index)
            put("time", 1795920000001L)
            put("queryStr", "synthetic.invalid")
        }
    )
}
