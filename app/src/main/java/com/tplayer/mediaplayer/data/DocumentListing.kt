package com.tplayer.mediaplayer.data

import android.content.Context
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CancellationException

/** Read folder metadata in one provider query, with a compatibility fallback. Call off the UI thread. */
object DocumentListing {
    data class Row(val document: DocumentFile, val name: String, val directory: Boolean, val bytes: Long, val mime: String)
    suspend fun read(context: Context, target: DocumentFile): List<Row> {
        val uri = target.uri
        try {
            val childUri = DocumentsContract.buildChildDocumentsUriUsingTree(uri, DocumentsContract.getDocumentId(uri))
            val columns = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE)
            val rows = mutableListOf<Row>()
            checkNotNull(context.contentResolver.query(childUri, columns, null, null, null)).use { cursor ->
                while (cursor.moveToNext()) {
                    currentCoroutineContext().ensureActive()
                    val child = DocumentsContract.buildDocumentUriUsingTree(uri, cursor.getString(0))
                    val doc = checkNotNull(DocumentFile.fromTreeUri(context, child))
                    // Fall back rather than accidentally operating on the tree root with an older provider/library.
                    check(doc.uri == child)
                    val mime = cursor.getString(2).orEmpty()
                    rows += Row(doc, cursor.getString(1) ?: "Untitled", mime == DocumentsContract.Document.MIME_TYPE_DIR,
                        if (cursor.isNull(3)) 0 else cursor.getLong(3).coerceAtLeast(0), mime)
                }
            }
            return rows
        } catch (e: CancellationException) { throw e }
        catch (e: SecurityException) { throw e }
        catch (_: Exception) {
            check(target.canRead()) { "Choose the folder again to restore access." }
            return target.listFiles().map { doc ->
                currentCoroutineContext().ensureActive()
                Row(doc, doc.name ?: "Untitled", doc.isDirectory, doc.length(), doc.type.orEmpty())
            }
        }
    }
}
