package com.tawheedxd.appsequencer

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

internal object RethinkDnsSchema {
    val textLimits = linkedMapOf(
        "appName" to 512, "packageName" to 255, "queryStr" to 1024, "flag" to 64,
        "resolver" to 2048, "typeName" to 256, "blockLists" to 8192, "serverIP" to 2048,
        "proxyId" to 256, "relayIP" to 2048, "response" to 32768, "status" to 128,
        "responseIps" to 16384, "resolverId" to 1024, "msg" to 8192, "region" to 128,
        "blockedTarget" to 2048, "blockedReason" to 4096
    )
    val booleanColumns = setOf("isBlocked", "upstreamBlock", "isCached", "dnssecOk", "dnssecValid", "isEch")
    val numericColumns = setOf("id", "uid", "time", "latency", "ttl", "isBlocked", "responseTime", "dnsType",
        "upstreamBlock", "isCached", "dnssecOk", "dnssecValid", "isEch")
    val columns = listOf("id", "uid", "appName", "packageName", "queryStr", "time", "flag", "resolver", "latency",
        "ttl", "typeName", "isBlocked", "blockLists", "serverIP", "proxyId", "relayIP", "responseTime", "response",
        "status", "dnsType", "responseIps", "resolverId", "msg", "upstreamBlock", "region", "isCached",
        "dnssecOk", "dnssecValid", "blockedTarget", "isEch", "blockedReason")

    fun validate(data: JSONObject) {
        require(data.keys().asSequence().toSet() == columns.toSet()) { "DNS 紀錄欄位不符" }
        textLimits.forEach { (name, maximum) ->
            val value = data.opt(name)
            require(value is String && value.length <= maximum && '\u0000' !in value) { "DNS 文字欄位無效或超過限制" }
        }
        numericColumns.forEach { name ->
            val raw = data.opt(name)
            require(raw is Byte || raw is Short || raw is Int || raw is Long) { "DNS 數字欄位不是整數" }
            val value = (raw as Number).toLong()
            val valid = when (name) {
                "id" -> value in 0..9007199254740991L
                "time" -> value in DNS_MIN_TIME until DNS_MAX_TIME
                "ttl" -> value in 0..4294967295L
                in booleanColumns -> value in 0..1
                else -> value in -1..2147483647L
            }
            require(valid) { "DNS 數字欄位超過限制" }
        }
    }
}

object RethinkDnsImporter {
    internal const val MAX_BACKUP_BYTES = 128L * 1024 * 1024
    internal const val MAX_DATABASE_BYTES = 256L * 1024 * 1024
    private val importLock = Any()
    private val temporaryName = Regex("rethink-dns-import-[A-Za-z0-9_-]+\\.db(?:-(?:wal|shm|journal))?")

    fun cleanupStale(context: Context) = synchronized(importLock) {
        var cleanupFailed = false
        context.cacheDir.listFiles()?.forEach { temporary ->
            if (temporary.isFile && temporaryName.matches(temporary.name) && !temporary.delete()) {
                cleanupFailed = true
            }
        }
        if (cleanupFailed) throw IOException("無法清除 DNS 匯入暫存檔案")
    }

    fun importBackup(context: Context, file: File, windows: List<DnsWindow>, store: DnsCaptureStore): Int =
        synchronized(importLock) { importBackupLocked(context, file, windows, store) }

    private fun importBackupLocked(context: Context, file: File, windows: List<DnsWindow>, store: DnsCaptureStore): Int {
        var temporary: File? = null
        var primaryFailure: Throwable? = null
        try {
            checkInterrupted()
            require(windows.isNotEmpty()) { "沒有待處理的 DNS 收集區間" }
            val capturedAt = System.currentTimeMillis()
            require(windows.all { it.endedAt <= capturedAt }) { "DNS 尾端收集時間尚未結束" }
            check(file.isFile && file.length() in 1..MAX_BACKUP_BYTES) { "DNS 備份不存在、為空或超過 128 MiB" }
            temporary = File.createTempFile("rethink-dns-import-", ".db", context.cacheDir)
            extractDatabase(file, temporary)
            val installationId = store.installationId
            check(installationId.isNotBlank()) { "DNS 安裝識別碼無效" }
            val identityResolver = DnsAppIdentityResolver(context)
            SQLiteDatabase.openDatabase(temporary.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { database ->
                checkSchema(database)
                return store.importWindows(windows.sortedWith(compareBy<DnsWindow> { it.startedAt }.thenBy { it.runId })) { window, consume ->
                    database.query("DnsLogs", RethinkDnsSchema.columns.toTypedArray(), "time >= ? AND time < ?",
                        arrayOf(window.startedAt.toString(), window.endedAt.toString()), null, null, "time ASC, id ASC").use { cursor ->
                        while (cursor.moveToNext()) {
                            checkInterrupted()
                            val data = identityResolver.resolve(readRow(cursor))
                            consume(DnsEvent(store.eventId(data), window.runId, window.startedAt, window.endedAt,
                                data = data, capturedAt = capturedAt))
                        }
                    }
                }
            }
        } catch (failure: Throwable) {
            primaryFailure = failure
            windows.forEach { window -> runCatching {
                store.markError(window.runId, "DNS 備份匯入失敗（${failure.javaClass.simpleName}），尚未完成的紀錄仍保留")
            } }
            throw IOException("DNS 備份無法匯入；請確認備份有效且包含完整 DNS 日誌", failure)
        } finally {
            val cleanup = runCatching {
                val cleanupFiles = buildList {
                    temporary?.let { database ->
                        add(database)
                        add(File(database.path + "-wal"))
                        add(File(database.path + "-shm"))
                        add(File(database.path + "-journal"))
                    }
                    add(file)
                }
                var cleanupError: IOException? = null
                cleanupFiles.forEach { temporaryFile ->
                    if (temporaryFile.exists() && !temporaryFile.delete()) {
                        if (cleanupError == null) cleanupError = IOException("無法清除 DNS 匯入暫存檔案")
                    }
                }
                cleanupError?.let { throw it }
            }.exceptionOrNull()
            if (cleanup != null) {
                if (primaryFailure != null) primaryFailure.addSuppressed(cleanup)
                else throw IOException("DNS 紀錄已匯入，但無法清除暫存檔案", cleanup)
            }
        }
    }

    private fun checkInterrupted() {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("DNS 匯入已中斷")
    }

    private fun extractDatabase(backup: File, target: File) {
        ZipFile(backup).use { archive ->
            var selected: ZipEntry? = null
            var compressedSize = 0L
            var entryCount = 0
            val entries = archive.entries()
            while (entries.hasMoreElements()) {
                checkInterrupted()
                val entry = entries.nextElement()
                entryCount++
                check(entryCount <= 10000) { "DNS 備份項目過多" }
                val name = entry.name.replace('\\', '/')
                check('\u0000' !in name && !name.startsWith('/') && !name.matches(Regex("^[A-Za-z]:.*")) &&
                    name.split('/').none { it == ".." }) { "DNS 備份含不安全的檔案路徑" }
                check(entry.compressedSize >= 0 && entry.compressedSize <= MAX_BACKUP_BYTES - compressedSize) {
                    "DNS 備份壓縮資料超過 128 MiB"
                }
                compressedSize += entry.compressedSize
                if (!entry.isDirectory && name.substringAfterLast('/') == "rethink_logs.db") {
                    check(selected == null) { "DNS 備份含重複的日誌資料庫" }
                    check(entry.size in 1..MAX_DATABASE_BYTES) { "DNS 日誌資料庫為空或超過 256 MiB" }
                    selected = entry
                }
            }
            val entry = checkNotNull(selected) { "DNS 備份沒有日誌資料庫" }
            archive.getInputStream(entry).use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(32768)
                    val checksum = CRC32()
                    var total = 0L
                    while (true) {
                        checkInterrupted()
                        val count = input.read(buffer)
                        if (count < 0) break
                        check(count <= MAX_DATABASE_BYTES - total) { "DNS 日誌解壓縮超過 256 MiB" }
                        output.write(buffer, 0, count)
                        checksum.update(buffer, 0, count)
                        total += count
                    }
                    check(total == entry.size) { "DNS 日誌解壓縮大小不符" }
                    check(entry.crc >= 0 && checksum.value == entry.crc) { "DNS 日誌壓縮檢查碼不符" }
                }
            }
        }
    }

    private fun checkSchema(database: SQLiteDatabase) {
        database.rawQuery("SELECT type FROM sqlite_master WHERE name = ? COLLATE NOCASE", arrayOf("DnsLogs")).use { cursor ->
            check(cursor.moveToFirst() && cursor.getString(0) == "table") { "DNS 備份缺少日誌資料表" }
        }
        val columns = database.rawQuery("PRAGMA table_info(DnsLogs)", null).use { cursor ->
            buildMap {
                while (cursor.moveToNext()) put(cursor.getString(1), cursor.getString(2).uppercase(Locale.ROOT))
            }
        }
        check(RethinkDnsSchema.columns.all { name ->
            columns[name] == if (name in RethinkDnsSchema.numericColumns) "INTEGER" else "TEXT"
        }) { "DNS 日誌資料表欄位或型別不符" }
    }

    private fun readRow(cursor: Cursor): JSONObject = JSONObject().apply {
        RethinkDnsSchema.columns.forEachIndexed { index, name ->
            if (name in RethinkDnsSchema.numericColumns) {
                check(cursor.getType(index) == Cursor.FIELD_TYPE_INTEGER) { "DNS 數字欄位無效" }
                put(name, cursor.getLong(index))
            } else {
                check(cursor.getType(index) == Cursor.FIELD_TYPE_STRING) { "DNS 文字欄位無效" }
                put(name, cursor.getString(index))
            }
        }
    }
}
