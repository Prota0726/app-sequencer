package com.tawheedxd.appsequencer

import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

object DnsCaptureTests {
    private const val BASE_TIME = 1767225600000L

    fun tests(context: Context): List<Pair<String, () -> Unit>> = listOf(
        "dnsCaptureWindowsPersistWithoutChangingTheirBounds" to {
            withFixture(context) { fixture ->
                val first = fixture.addWindow(1000, 2000)
                val second = fixture.addWindow(2000, 3000)
                fixture.store.addWindow(first.runId, first.startedAt, first.endedAt)
                check(fixture.store.pendingWindows(BASE_TIME + 1999).isEmpty())
                check(fixture.store.pendingWindows(BASE_TIME + 2000) == listOf(first))
                check(fixture.store.nextWindowTime() == first.endedAt)
                check(DnsCaptureStore(context, fixture.databaseName).window(second.runId) == second)
                check(runCatching { fixture.store.addWindow(first.runId, first.startedAt, first.endedAt + 1) }.isFailure)
                check(fixture.store.window(first.runId) == first)
                fixture.store.markError(first.runId, "測試匯入錯誤")
                check(fixture.store.pendingWindows(BASE_TIME + 3000).size == 2)
            }
        },
        "dnsBackupUsesOriginalHalfOpenTimeRangeAndPreservesAllColumns" to {
            withFixture(context) { fixture ->
                val target = fixture.addWindow(1000, 2000)
                val rows = listOf(row(1, 999), row(2, 1000), row(3, 1999), row(4, 2000))
                rows[1].put("uid", 2147483647L).put("ttl", 4294967295L).put("isCached", 1L)
                    .put("queryStr", "synthetic.example.").put("response", "測試回應\"內容\"")
                val backup = fixture.backup(fixture.source(rows), "folder/rethink_logs.db")
                check(RethinkDnsImporter.importBackup(fixture.context, backup, listOf(target), fixture.store) == 2)
                check(!backup.exists())
                check(fixture.importTemporaryFiles().isEmpty())
                val events = fixture.store.pendingEvents()
                check(events.map { it.data.getLong("id") } == listOf(2L, 3L))
                check(events.first().data.length() == 31)
                check(events.first().data.getLong("uid") == 2147483647L)
                check(events.first().data.getLong("ttl") == 4294967295L)
                check(events.first().data.getLong("isCached") == 1L)
                check(events.first().data.getString("response") == rows[1].getString("response"))
                check(events.all { it.runId == target.runId && it.windowStart == target.startedAt && it.windowEnd == target.endedAt })
                check(events.first().toJson().getJSONObject("data").length() == 31)
                check(fixture.store.window(target.runId)?.let { it.status == "imported" && it.count == 2 } == true)
                check(fixture.store.pendingWindows().isEmpty() && fixture.store.nextWindowTime() == null)
            }
        },
        "dnsStableIdsDeduplicateReimportsAndOverlappingWindowsAfterAcknowledgement" to {
            withFixture(context) { fixture ->
                val first = fixture.addWindow(1000, 3000)
                val second = fixture.addWindow(2000, 4000)
                val data = row(1, 2500)
                val source = fixture.source(listOf(data))
                val initialId = fixture.store.eventId(data)
                check(initialId.matches(Regex("[0-9a-f]{64}")))
                check(DnsCaptureStore(context, fixture.databaseName).eventId(data) == initialId)
                check(RethinkDnsImporter.importBackup(fixture.context, fixture.backup(source), listOf(second, first), fixture.store) == 1)
                check(fixture.store.pendingEventCount() == 1)
                check(fixture.store.pendingEvents().single().runId == first.runId)
                check(fixture.store.window(first.runId)?.count == 1 && fixture.store.window(second.runId)?.count == 1)
                fixture.store.acknowledge(listOf(initialId))
                check(fixture.store.pendingEventCount() == 0)
                check(RethinkDnsImporter.importBackup(fixture.context, fixture.backup(source), listOf(first, second), fixture.store) == 0)
                check(fixture.store.pendingEventCount() == 0)
            }
        },
        "dnsAcknowledgementNeverRemovesOtherPendingRecords" to {
            withFixture(context) { fixture ->
                val target = fixture.addWindow(1000, 3000)
                RethinkDnsImporter.importBackup(fixture.context, fixture.backup(fixture.source(listOf(row(1, 1500), row(2, 2500)))),
                    listOf(target), fixture.store)
                val events = fixture.store.pendingEvents()
                fixture.store.acknowledge(listOf(events.first().eventId, "unknown"))
                check(fixture.store.pendingEvents().map { it.eventId } == listOf(events.last().eventId))
                check(DnsCaptureStore(context, fixture.databaseName).pendingEventCount() == 1)
            }
        },
        "dnsEmptyBackupMarksWindowImportedWithoutInventingRecords" to {
            withFixture(context) { fixture ->
                val target = fixture.addWindow(1000, 2000)
                check(RethinkDnsImporter.importBackup(fixture.context, fixture.backup(fixture.source(emptyList())),
                    listOf(target), fixture.store) == 0)
                check(fixture.store.pendingEventCount() == 0)
                check(fixture.store.window(target.runId)?.let { it.status == "imported" && it.count == 0 } == true)
            }
        },
        "dnsCorruptZipAndMissingDatabaseAreRejectedAndRemoved" to {
            withFixture(context) { fixture ->
                val target = fixture.addWindow(1000, 2000)
                val broken = File(fixture.directory, "broken.rbk").apply { writeText("not a zip") }
                check(runCatching { RethinkDnsImporter.importBackup(fixture.context, broken, listOf(target), fixture.store) }.isFailure)
                check(!broken.exists() && fixture.importTemporaryFiles().isEmpty())
                val missing = fixture.archive(listOf("preferences.xml" to "synthetic-only".toByteArray()))
                check(runCatching { RethinkDnsImporter.importBackup(fixture.context, missing, listOf(target), fixture.store) }.isFailure)
                check(!missing.exists() && fixture.store.pendingEventCount() == 0)
                check(fixture.store.window(target.runId)?.status == "error")
            }
        },
        "dnsZipSlipAndDuplicateDatabasesAreRejectedWithoutExtractingOtherFiles" to {
            withFixture(context) { fixture ->
                val target = fixture.addWindow(1000, 2000)
                val database = fixture.source(listOf(row(1, 1500))).readBytes()
                val archives = listOf(
                    fixture.archive(listOf("../rethink_logs.db" to database)),
                    fixture.archive(listOf("rethink_logs.db" to database, "nested/rethink_logs.db" to database)),
                    fixture.archive(listOf("C:\\rethink_logs.db" to database))
                )
                archives.forEach { backup ->
                    check(runCatching { RethinkDnsImporter.importBackup(fixture.context, backup, listOf(target), fixture.store) }.isFailure)
                    check(!backup.exists())
                }
                check(fixture.store.pendingEventCount() == 0 && fixture.importTemporaryFiles().isEmpty())
                val valid = fixture.archive(listOf("rethink_logs.db" to database, "preferences.xml" to "synthetic-only".toByteArray(),
                    "wireguard/config.conf" to "synthetic-only".toByteArray()))
                check(RethinkDnsImporter.importBackup(fixture.context, valid, listOf(target), fixture.store) == 1)
                check(!File(fixture.directory, "preferences.xml").exists() && !File(fixture.directory, "wireguard").exists())
            }
        },
        "dnsOversizedCompressedInputIsRejectedBeforeExtraction" to {
            withFixture(context) { fixture ->
                val target = fixture.addWindow(1000, 2000)
                val oversized = File(fixture.directory, "oversized.rbk")
                RandomAccessFile(oversized, "rw").use { it.setLength(RethinkDnsImporter.MAX_BACKUP_BYTES + 1) }
                check(runCatching { RethinkDnsImporter.importBackup(fixture.context, oversized, listOf(target), fixture.store) }.isFailure)
                check(!oversized.exists() && fixture.importTemporaryFiles().isEmpty())
                check(fixture.store.pendingEventCount() == 0)
            }
        },
        "dnsOversizedDeclaredDatabaseIsRejectedBeforeDecompression" to {
            withFixture(context) { fixture ->
                val target = fixture.addWindow(1000, 2000)
                val backup = fixture.backup(fixture.source(emptyList()))
                val bytes = backup.readBytes()
                val signature = byteArrayOf(0x50, 0x4b, 0x01, 0x02)
                val header = (0..bytes.size - 46).first { offset ->
                    signature.indices.all { index -> bytes[offset + index] == signature[index] }
                }
                val declared = RethinkDnsImporter.MAX_DATABASE_BYTES + 1
                repeat(4) { index -> bytes[header + 24 + index] = (declared ushr (index * 8)).toByte() }
                backup.writeBytes(bytes)
                check(runCatching { RethinkDnsImporter.importBackup(fixture.context, backup, listOf(target), fixture.store) }.isFailure)
                check(!backup.exists() && fixture.importTemporaryFiles().isEmpty())
                check(fixture.store.pendingEventCount() == 0)
            }
        },
        "dnsDatabaseChecksumMismatchIsRejectedAndRemoved" to {
            withFixture(context) { fixture ->
                val target = fixture.addWindow(1000, 2000)
                val backup = fixture.backup(fixture.source(listOf(row(1, 1500))))
                val bytes = backup.readBytes()
                val signature = byteArrayOf(0x50, 0x4b, 0x01, 0x02)
                val header = (0..bytes.size - 46).first { offset ->
                    signature.indices.all { index -> bytes[offset + index] == signature[index] }
                }
                bytes[header + 16] = (bytes[header + 16].toInt() xor 1).toByte()
                backup.writeBytes(bytes)
                check(runCatching { RethinkDnsImporter.importBackup(fixture.context, backup, listOf(target), fixture.store) }.isFailure)
                check(!backup.exists() && fixture.importTemporaryFiles().isEmpty())
                check(fixture.store.pendingEventCount() == 0)
            }
        },
        "dnsSchemaMismatchDoesNotChangePendingEvents" to {
            withFixture(context) { fixture ->
                val first = fixture.addWindow(1000, 2000)
                RethinkDnsImporter.importBackup(fixture.context, fixture.backup(fixture.source(listOf(row(1, 1500)))),
                    listOf(first), fixture.store)
                val existing = fixture.store.pendingEvents().single().eventId
                val target = fixture.addWindow(2000, 3000)
                val source = File(fixture.directory, "wrong-schema.db")
                SQLiteDatabase.openOrCreateDatabase(source, null).use { database ->
                    database.execSQL("CREATE TABLE DnsLogs (id INTEGER NOT NULL, time INTEGER NOT NULL)")
                }
                val backup = fixture.backup(source)
                check(runCatching { RethinkDnsImporter.importBackup(fixture.context, backup, listOf(target), fixture.store) }.isFailure)
                check(!backup.exists() && fixture.importTemporaryFiles().isEmpty())
                check(fixture.store.pendingEvents().map { it.eventId } == listOf(existing))
                check(fixture.store.window(target.runId)?.status == "error")
            }
        },
        "dnsInvalidLaterWindowRollsBackAllWindowsFromTheBackup" to {
            withFixture(context) { fixture ->
                val first = fixture.addWindow(1000, 2000)
                val second = fixture.addWindow(2000, 3000)
                val invalid = row(2, 2500).put("queryStr", "invalid\u0000.example")
                val backup = fixture.backup(fixture.source(listOf(row(1, 1500), invalid)))
                check(runCatching { RethinkDnsImporter.importBackup(fixture.context, backup, listOf(first, second), fixture.store) }.isFailure)
                check(fixture.store.pendingEventCount() == 0)
                check(fixture.store.window(first.runId)?.let { it.status == "error" && it.count == 0 } == true)
                check(fixture.store.window(second.runId)?.let { it.status == "error" && it.count == 0 } == true)
                check(!backup.exists() && fixture.importTemporaryFiles().isEmpty())
            }
        },
        "dnsSourceIdsKeepDifferentTypesAndRepeatedQueriesDistinct" to {
            withFixture(context) { fixture ->
                val original = row(1, 1500)
                val same = JSONObject(original.toString())
                check(fixture.store.eventId(original) == fixture.store.eventId(same))
                check(fixture.store.eventId(original) != fixture.store.eventId(JSONObject(original.toString()).put("id", 2L)))
                check(fixture.store.eventId(original) != fixture.store.eventId(JSONObject(original.toString()).put("typeName", "AAAA")))
                val otherName = "dns_identity_test_${UUID.randomUUID()}.db"
                val other = DnsCaptureStore(context, otherName)
                try { check(fixture.store.eventId(original) != other.eventId(original)) }
                finally { context.deleteDatabase(otherName) }
            }
        },
        "dnsEventRejectsOversizedAndNonIntegerDataWithoutTruncation" to {
            withFixture(context) { fixture ->
                val target = fixture.addWindow(1000, 2000)
                val original = row(1, 1500)
                val invalidRows = listOf(
                    JSONObject(original.toString()).put("response", "x".repeat(32769)),
                    JSONObject(original.toString()).put("isBlocked", 2L),
                    JSONObject(original.toString()).put("uid", 2147483648L),
                    JSONObject(original.toString()).put("ttl", 4294967296L),
                    JSONObject(original.toString()).put("latency", 1.5),
                    JSONObject(original.toString()).put("queryStr", JSONObject.NULL),
                    JSONObject(original.toString()).put("unexpected", "value")
                )
                invalidRows.forEach { data ->
                    check(runCatching { DnsEvent(fixture.store.eventId(original), target.runId, target.startedAt, target.endedAt, data = data) }.isFailure)
                }
                check(fixture.store.pendingEventCount() == 0)
            }
        }
    )

    private fun row(id: Long, offset: Long): JSONObject = JSONObject().apply {
        RethinkDnsSchema.columns.forEach { name -> put(name, if (name in RethinkDnsSchema.numericColumns) 0L else "") }
        put("id", id)
        put("uid", -1L)
        put("time", BASE_TIME + offset)
        put("queryStr", "synthetic.example.")
        put("typeName", "A")
        put("ttl", 60L)
        put("responseIps", "192.0.2.1")
    }

    private fun withFixture(context: Context, action: (Fixture) -> Unit) {
        val fixture = Fixture(context)
        try { action(fixture) }
        finally {
            context.deleteDatabase(fixture.databaseName)
            fixture.directory.walkBottomUp().forEach { check(it.delete() || !it.exists()) }
        }
    }

    private class Fixture(base: Context) {
        val databaseName = "dns_capture_test_${UUID.randomUUID()}.db"
        val directory = File(base.cacheDir, "dns-capture-test-${UUID.randomUUID()}").apply { check(mkdir()) }
        val context: Context = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getCacheDir(): File = directory
        }
        val store = DnsCaptureStore(context, databaseName)

        fun addWindow(start: Long, end: Long): DnsWindow {
            val runId = UUID.randomUUID().toString()
            store.addWindow(runId, BASE_TIME + start, BASE_TIME + end)
            return checkNotNull(store.window(runId))
        }

        fun source(rows: List<JSONObject>): File {
            val source = File(directory, "source-${UUID.randomUUID()}.db")
            SQLiteDatabase.openOrCreateDatabase(source, null).use { database ->
                database.execSQL("CREATE TABLE DnsLogs (" + RethinkDnsSchema.columns.joinToString(",") { name ->
                    "\"$name\" ${if (name in RethinkDnsSchema.numericColumns) "INTEGER" else "TEXT"} NOT NULL"
                } + ")")
                database.beginTransaction()
                try {
                    rows.forEach { row ->
                        database.insertOrThrow("DnsLogs", null, ContentValues().apply {
                            RethinkDnsSchema.columns.forEach { name ->
                                if (name in RethinkDnsSchema.numericColumns) put(name, row.getLong(name))
                                else put(name, row.getString(name))
                            }
                        })
                    }
                    database.setTransactionSuccessful()
                } finally { database.endTransaction() }
            }
            return source
        }

        fun backup(source: File, entryName: String = "rethink_logs.db"): File = archive(listOf(entryName to source.readBytes()))

        fun archive(entries: List<Pair<String, ByteArray>>): File {
            val backup = File(directory, "backup-${UUID.randomUUID()}.rbk")
            ZipOutputStream(backup.outputStream()).use { output ->
                entries.forEach { (name, bytes) ->
                    output.putNextEntry(ZipEntry(name))
                    output.write(bytes)
                    output.closeEntry()
                }
            }
            return backup
        }

        fun importTemporaryFiles(): List<File> = directory.listFiles().orEmpty().filter { it.name.startsWith("rethink-dns-import-") }
    }
}
