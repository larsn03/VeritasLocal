package android.provider

import android.content.ContentResolver
import android.net.Uri
import java.io.File
import java.net.URI

/** Desktop-Ersatz: ein Dokument ist eine Datei (inkl. Windows-UNC-Pfade). */
object DocumentsContract {
    @JvmStatic fun deleteDocument(resolver: ContentResolver, uri: Uri): Boolean {
        val file = when (uri.scheme) {
            "file" -> runCatching { File(URI(uri.toString())) }.getOrNull() ?: uri.path?.let(::File)
            null -> uri.path?.let(::File)
            else -> null
        }
        return file?.delete() ?: false
    }
}
