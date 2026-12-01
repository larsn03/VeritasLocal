package com.veritas.localresearch.docs

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract

/** Dateien eines gewaehlten Ordners samt Unterordnern (Android: Ordner aus dem Dateiauswahl-Dialog). */
object FolderFiles {
    data class Entry(val uri: Uri, val name: String, val size: Long)

    /** Unterstuetzte Dateien, nach Namen sortiert; versteckte Ordner und Zyklen werden uebersprungen. */
    fun list(context: Context, tree: Uri, max: Int = 2000): List<Entry> {
        val out = ArrayList<Entry>()
        val cr = context.contentResolver
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        val visited = HashSet<String>().apply { add(rootId) }
        val stack = ArrayDeque(listOf(rootId to 0))
        val cols = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE
        )
        while (stack.isNotEmpty() && out.size < max) {
            val (id, depth) = stack.removeLast()
            if (depth > 32) continue
            cr.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, id), cols, null, null, null)?.use { c ->
                while (c.moveToNext() && out.size < max) {
                    val childId = c.getString(0) ?: continue
                    val name = c.getString(1) ?: continue
                    if (name.startsWith(".")) continue
                    if (c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) {
                        if (visited.add(childId)) stack.add(childId to (depth + 1))
                    } else if (DocumentParser.supportedName(name)) {
                        out.add(Entry(DocumentsContract.buildDocumentUriUsingTree(tree, childId), name, if (c.isNull(3)) -1L else c.getLong(3)))
                    }
                }
            }
        }
        return out.sortedBy { it.name.lowercase() }
    }
}
