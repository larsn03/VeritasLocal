package android.content

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.Properties

/** Desktop-Ersatz fuer android.content.SharedPreferences mit den genutzten Methoden. */
interface SharedPreferences {
    fun getString(key: String, defValue: String?): String?
    fun getStringSet(key: String, defValues: Set<String>?): Set<String>?
    fun getInt(key: String, defValue: Int): Int
    fun getLong(key: String, defValue: Long): Long
    fun getBoolean(key: String, defValue: Boolean): Boolean
    fun contains(key: String): Boolean
    fun edit(): Editor

    interface Editor {
        fun putString(key: String, value: String?): Editor
        fun putStringSet(key: String, values: Set<String>?): Editor
        fun putInt(key: String, value: Int): Editor
        fun putLong(key: String, value: Long): Editor
        fun putBoolean(key: String, value: Boolean): Editor
        fun remove(key: String): Editor
        fun clear(): Editor
        fun apply()
        fun commit(): Boolean
    }
}

/** Speichert Einstellungen als Properties-Datei; atomares Ersetzen + 0600-Dateirechte auf Unix (API-Key-Schutz). */
internal class FileSharedPreferences(private val file: File) : SharedPreferences {
    private val props = Properties()
    private var dirty = false
    private var flushScheduled = false

    init {
        if (file.exists()) runCatching { file.inputStream().use { props.load(it) } }
        // Beim Beenden noch ausstehende apply()-Schreibvorgaenge nachholen
        runCatching { Runtime.getRuntime().addShutdownHook(Thread { flushNow() }) }
    }

    /** Schreibt die Datei sofort, wenn Aenderungen ausstehen. */
    @Synchronized private fun flushNow(): Boolean {
        if (!dirty) return true
        val ok = runCatching { writeFile() }.isSuccess
        if (ok) dirty = false
        return ok
    }

    @Synchronized private fun scheduleFlush() {
        if (flushScheduled) return
        flushScheduled = true
        FLUSHER.schedule({
            synchronized(this) { flushScheduled = false }
            flushNow()
        }, 300, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    private fun writeFile() {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        Files.deleteIfExists(tmp.toPath())
        // Temp-Datei gleich mit 0600 anlegen (kein Zeitfenster mit offenen Rechten); ohne POSIX normal anlegen
        val posix = runCatching {
            Files.createFile(tmp.toPath(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        }.isSuccess
        if (!posix) Files.createFile(tmp.toPath())
        tmp.outputStream().use { props.store(it, null) }
        try {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    @Synchronized private fun raw(key: String): String? = props.getProperty(key)

    override fun getString(key: String, defValue: String?) = raw(key) ?: defValue
    override fun getStringSet(key: String, defValues: Set<String>?): Set<String>? =
        raw(key)?.let { v -> if (v.isEmpty()) emptySet() else v.split(SEP).toSet() } ?: defValues
    override fun getInt(key: String, defValue: Int) = raw(key)?.toIntOrNull() ?: defValue
    override fun getLong(key: String, defValue: Long) = raw(key)?.toLongOrNull() ?: defValue
    override fun getBoolean(key: String, defValue: Boolean) = raw(key)?.toBooleanStrictOrNull() ?: defValue
    override fun contains(key: String) = raw(key) != null

    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        private val changes = LinkedHashMap<String, String?>()
        private var clearAll = false
        override fun putString(key: String, value: String?) = apply { changes[key] = value }
        override fun putStringSet(key: String, values: Set<String>?) = apply { changes[key] = values?.joinToString(SEP) }
        override fun putInt(key: String, value: Int) = apply { changes[key] = value.toString() }
        override fun putLong(key: String, value: Long) = apply { changes[key] = value.toString() }
        override fun putBoolean(key: String, value: Boolean) = apply { changes[key] = value.toString() }
        override fun remove(key: String) = apply { changes[key] = null }
        override fun clear() = apply { clearAll = true }
        private fun mutate() = synchronized(this@FileSharedPreferences) {
            if (clearAll) props.clear()
            for ((k, v) in changes) if (v == null) props.remove(k) else props.setProperty(k, v)
            dirty = true
        }
        // apply(): im Speicher sofort, auf Platte gebuendelt nach ca. 300 ms (nicht bei jedem Tastendruck)
        override fun apply() { mutate(); scheduleFlush() }
        override fun commit(): Boolean { mutate(); return flushNow() }
    }

    private companion object {
        val FLUSHER: java.util.concurrent.ScheduledExecutorService = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "prefs-flush").apply { isDaemon = true }
        }
        const val SEP = "\u001F" }
}
