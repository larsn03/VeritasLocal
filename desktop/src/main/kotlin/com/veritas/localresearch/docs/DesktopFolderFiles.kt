package com.veritas.localresearch.docs

import android.content.Context
import android.net.Uri
import java.io.File

/** Dateien eines gewaehlten Ordners samt Unterordnern (Desktop: Ordner im Dateisystem, mit Symlink-Zyklenschutz). */
object FolderFiles {
    data class Entry(val uri: Uri, val name: String, val size: Long)

    /** Unterstuetzte Dateien, nach Namen sortiert; versteckte Ordner, Dateien und Symlink-Zyklen werden uebersprungen. */
    @Suppress("UNUSED_PARAMETER")
    fun list(context: Context, tree: Uri, max: Int = 2000): List<Entry> {
        // UNC-Pfade (file://server/share) lassen File(URI) scheitern; dann ueber Path, sonst leere Liste statt Absturz
        val uri = runCatching { java.net.URI(tree.toString()) }.getOrNull() ?: return emptyList()
        val root = runCatching { File(uri) }.recoverCatching { java.nio.file.Paths.get(uri).toFile() }.getOrNull() ?: return emptyList()
        if (!root.isDirectory) return emptyList()
        val visitedDirs = HashSet<String>()
        val out = ArrayList<Entry>()
        fun walk(dir: File, depth: Int) {
            if (depth > 32 || out.size >= max) return
            val canonical = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)
            if (!visitedDirs.add(canonical)) return
            val children = dir.listFiles() ?: return
            for (f in children) {
                if (out.size >= max) break
                if (f.name.startsWith(".")) continue
                if (f.isDirectory) {
                    walk(f, depth + 1)
                } else if (f.isFile && DocumentParser.supportedName(f.name)) {
                    out.add(Entry(Uri.fromFile(f), f.name, f.length()))
                }
            }
        }
        walk(root, 0)
        return out.sortedBy { it.name.lowercase() }
    }
}
