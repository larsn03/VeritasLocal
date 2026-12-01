package android.content

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class FileSharedPreferencesTest {
    @Test
    fun applyIsVisibleAtOnceAndWrittenLater() {
        val f = File(Files.createTempDirectory("prefs").toFile(), "p.properties")
        val p = FileSharedPreferences(f)
        p.edit().putString("k", "v").apply()
        assertEquals("v", p.getString("k", null))
        Thread.sleep(800)
        assertTrue(f.isFile)
        assertEquals("v", FileSharedPreferences(f).getString("k", null))
    }

    @Test
    fun commitWritesNow() {
        val f = File(Files.createTempDirectory("prefs").toFile(), "p.properties")
        val p = FileSharedPreferences(f)
        assertTrue(p.edit().putInt("n", 3).commit())
        assertEquals(3, FileSharedPreferences(f).getInt("n", 0))
    }
}
