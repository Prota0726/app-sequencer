package com.tawheedxd.appsequencer

import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.Executors

class DnsBackupDocumentsProvider : DocumentsProvider() {
    override fun onCreate(): Boolean = true

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val cursor = MatrixCursor(projection ?: ROOT_COLUMNS)
        if (DnsExportBridge.pending() != null) addRow(cursor, mapOf(
            Root.COLUMN_ROOT_ID to ROOT_ID,
            Root.COLUMN_DOCUMENT_ID to ROOT_ID,
            Root.COLUMN_TITLE to DnsExportBridge.ROOT_TITLE,
            Root.COLUMN_SUMMARY to "僅接收本次 RethinkDNS 備份，解析 DNS 後刪除",
            Root.COLUMN_FLAGS to (Root.FLAG_SUPPORTS_CREATE or Root.FLAG_LOCAL_ONLY),
            Root.COLUMN_MIME_TYPES to "application/octet-stream",
            Root.COLUMN_ICON to R.drawable.ic_app,
            Root.COLUMN_AVAILABLE_BYTES to DnsExportBridge.MAX_BACKUP_BYTES
        ))
        return cursor
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val cursor = MatrixCursor(projection ?: DOCUMENT_COLUMNS)
        if (documentId == ROOT_ID) addRoot(cursor) else {
            val pending = requirePending(documentId)
            addFile(cursor, pending, File(DnsExportBridge.backupDirectory(providerContext()), pending.filename))
        }
        return cursor
    }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor {
        if (parentDocumentId != ROOT_ID) throw FileNotFoundException("Unknown directory")
        return MatrixCursor(projection ?: DOCUMENT_COLUMNS)
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean =
        parentDocumentId == ROOT_ID && DnsExportBridge.pending()?.id == documentId

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String = synchronized(DnsExportBridge.lock) {
        val pending = DnsExportBridge.pending() ?: throw FileNotFoundException("No pending export")
        if (parentDocumentId != ROOT_ID || displayName != pending.filename || mimeType != "application/octet-stream" || pending.created) {
            throw FileNotFoundException("Unexpected export document")
        }
        pending.created = true
        pending.id
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        val app = providerContext().applicationContext
        val pending = synchronized(DnsExportBridge.lock) {
            val active = requirePending(documentId)
            if (callingPackage != DnsExportBridge.RETHINK_PACKAGE || mode !in setOf("w", "wt") || !active.created || active.opened) {
                throw FileNotFoundException("Export is write-once and RethinkDNS-only")
            }
            signal?.throwIfCanceled()
            active.opened = true
            active
        }
        val descriptors = ParcelFileDescriptor.createReliablePipe()
        val reader = descriptors[0]
        val writer = descriptors[1]
        DnsExportBridge.registerWriter(pending.id) { runCatching { reader.closeWithError("Export cancelled") } }
        signal?.setOnCancelListener { runCatching { reader.closeWithError("Export cancelled") } }
        WORKER.execute {
            val destination = File(DnsExportBridge.backupDirectory(app), pending.filename)
            var success = false
            try {
                ParcelFileDescriptor.AutoCloseInputStream(reader).use { input ->
                    destination.outputStream().buffered().use { output ->
                        val buffer = ByteArray(32768)
                        val pollDescriptor = StructPollfd().apply {
                            fd = reader.fileDescriptor
                            events = OsConstants.POLLIN.toShort()
                        }
                        var total = 0L
                        while (true) {
                            if (DnsExportBridge.pending()?.id != pending.id) throw java.io.IOException("Export expired")
                            if (Os.poll(arrayOf(pollDescriptor), 500) == 0) continue
                            if ((pollDescriptor.revents.toInt() and (OsConstants.POLLERR or OsConstants.POLLNVAL)) != 0) {
                                throw java.io.IOException("Export pipe failed")
                            }
                            val count = input.read(buffer)
                            if (count < 0) break
                            total += count
                            if (total > DnsExportBridge.MAX_BACKUP_BYTES || DnsExportBridge.pending()?.id != pending.id) {
                                throw java.io.IOException("Export size or lifetime exceeded")
                            }
                            output.write(buffer, 0, count)
                        }
                        if (total == 0L) throw java.io.IOException("Empty export")
                    }
                }
                success = true
            } catch (_: Exception) {
                runCatching { reader.closeWithError("Export failed") }
                destination.delete()
            } finally {
                DnsExportBridge.archiveClosed(app, pending.id, success)
            }
        }
        return writer
    }

    private fun requirePending(documentId: String): DnsExportRequest =
        DnsExportBridge.pending()?.takeIf { it.id == documentId } ?: throw FileNotFoundException("Export expired")

    private fun providerContext(): Context = context ?: throw FileNotFoundException("Provider unavailable")

    private fun addRoot(cursor: MatrixCursor) = addRow(cursor, mapOf(
        Document.COLUMN_DOCUMENT_ID to ROOT_ID,
        Document.COLUMN_DISPLAY_NAME to DnsExportBridge.ROOT_TITLE,
        Document.COLUMN_MIME_TYPE to Document.MIME_TYPE_DIR,
        Document.COLUMN_FLAGS to Document.FLAG_DIR_SUPPORTS_CREATE
    ))

    private fun addFile(cursor: MatrixCursor, pending: DnsExportRequest, file: File) = addRow(cursor, mapOf(
        Document.COLUMN_DOCUMENT_ID to pending.id,
        Document.COLUMN_DISPLAY_NAME to pending.filename,
        Document.COLUMN_MIME_TYPE to "application/octet-stream",
        Document.COLUMN_FLAGS to Document.FLAG_SUPPORTS_WRITE,
        Document.COLUMN_SIZE to file.length()
    ))

    private fun addRow(cursor: MatrixCursor, values: Map<String, Any>) {
        cursor.addRow(cursor.columnNames.map { values[it] }.toTypedArray())
    }

    companion object {
        private const val ROOT_ID = "dns-inbox"
        private val ROOT_COLUMNS = arrayOf(Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE,
            Root.COLUMN_SUMMARY, Root.COLUMN_FLAGS, Root.COLUMN_MIME_TYPES, Root.COLUMN_ICON, Root.COLUMN_AVAILABLE_BYTES)
        private val DOCUMENT_COLUMNS = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE, Document.COLUMN_FLAGS, Document.COLUMN_SIZE)
        private val WORKER = Executors.newSingleThreadExecutor()
    }
}
