package com.veritas.localresearch

import android.content.SharedPreferences
import com.veritas.localresearch.llm.LlamaEngine
import com.veritas.localresearch.llm.UnigramTokenizer
import com.veritas.localresearch.pipeline.modelSizeB
import com.veritas.localresearch.scraping.SearchEngine
import com.veritas.localresearch.scraping.SearchEngineGovernor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Pruefungen zu ModelSize, Unigram-Cache, SearchEngineGovernor und dem ChatML-Ausweichprompt. */
class AuditV191NativeTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // ---- ModelSize ----

    @Test
    fun modelSizeTakesTotalOfMoe() {
        assertEquals(30f, modelSizeB("Qwen3-30B-A3B-Q4_K_M.gguf")!!, 0.001f)
        assertEquals(2.7f, modelSizeB("Qwen1.5-MoE-A2.7B.gguf")!!, 0.001f)
        assertEquals(7f, modelSizeB("Model2.5-7B-Instruct.gguf")!!, 0.001f)
    }

    @Test
    fun modelSizeSkipsInvalidFirstMatch() {
        // "12B" steht direkt hinter einem Buchstaben und zaehlt nicht; der spaetere Treffer schon
        assertEquals(7f, modelSizeB("ab12B-7B.gguf")!!, 0.001f)
        assertNull(modelSizeB("heatpump-notes.gguf"))
    }

    // ---- UnigramTokenizer ----

    private fun vocabJson(vararg entries: Pair<String, String>): String =
        "{\"model\":{\"vocab\":[" + entries.joinToString(",") { "[\"${it.first}\",${it.second}]" } + "]}}"

    private val base = arrayOf("<s>" to "0", "</s>" to "0", "<pad>" to "0", "<unk>" to "0", "▁" to "-1")

    @Test
    fun unigramCacheIsRejectedWhenSizeChanges() {
        val json = File(tmp.root, "tokenizer.json")
        json.writeText(vocabJson(*base, "▁solar" to "-2"), Charsets.UTF_8)
        val first = UnigramTokenizer(json)
        assertTrue(first.encode("storage").size > 1) // Stueck fehlt noch; dabei entsteht der Cache
        val cache = File(tmp.root, "tokenizer.json.bin")
        assertTrue(cache.exists())

        // Neue JSON-Datei mit anderer Groesse, aber aelterem Zeitstempel als der Cache: der Cache darf nicht gelten
        json.writeText(vocabJson(*base, "▁solar" to "-2", "▁storage" to "-1"), Charsets.UTF_8)
        json.setLastModified(cache.lastModified() - 10_000L)
        val second = UnigramTokenizer(json)
        assertEquals(1, second.encode("storage").size)
    }

    @Test
    fun unigramNonFiniteScoreDoesNotSwallowPrefix() {
        val json = File(tmp.root, "tokenizer.json")
        json.writeText(vocabJson(*base, "x" to "-Infinity", "y" to "NaN"), Charsets.UTF_8)
        val tok = UnigramTokenizer(json)
        val ids = tok.encode("xy")
        // Praefix-Stueck, x und y: nichts wird verschluckt oder als unbekannt verworfen
        assertEquals(listOf(4, 5, 6), ids)
    }

    // ---- SearchEngineGovernor ----

    // SharedPreferences gibt es auf Android und als Desktop-Ersatz mit verschiedenen Signaturen: ein Proxy passt auf beide
    private class FakePrefs {
        val map = HashMap<String, Any?>()
        val prefs: SharedPreferences = java.lang.reflect.Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java)
        ) { _, method, args ->
            when {
                method.name.startsWith("get") && args != null && args.size == 2 -> map[args[0] as String] ?: args[1]
                method.name == "contains" -> map.containsKey(args[0] as String)
                method.name == "edit" -> editor()
                else -> null
            }
        } as SharedPreferences

        private fun editor(): SharedPreferences.Editor {
            lateinit var ed: SharedPreferences.Editor
            ed = java.lang.reflect.Proxy.newProxyInstance(
                SharedPreferences.Editor::class.java.classLoader,
                arrayOf(SharedPreferences.Editor::class.java)
            ) { _, method, args ->
                when {
                    method.name.startsWith("put") -> { map[args[0] as String] = args[1]; ed }
                    method.name == "remove" -> { map.remove(args[0] as String); ed }
                    method.name == "clear" -> { map.clear(); ed }
                    method.name == "commit" -> true
                    else -> null
                }
            } as SharedPreferences.Editor
            return ed
        }
    }

    @Test
    fun governorCooldownIsClampedAfterBackwardClockJump() {
        val fake = FakePrefs(); val prefs = fake.prefs
        val gov = SearchEngineGovernor(prefs)
        val now = System.currentTimeMillis()
        // Gespeichert mit "zu spaeter" Wanduhr (Uhr sprang zurueck): zehn Tage voraus
        fake.map["cool_${SearchEngine.BING.id}"] = now + 10L * 24 * 3_600_000L
        assertTrue(gov.isCooling(SearchEngine.BING, now))
        assertTrue(gov.cooldownUntil(SearchEngine.BING) <= now + 4 * 3_600_000L + 5_000L)
        // Nach hoechstens vier Stunden ist die Pause vorbei
        assertFalse(gov.isCooling(SearchEngine.BING, now + 4 * 3_600_000L + 10_000L))
    }

    @Test
    fun governorBrowserWindowIsClamped() {
        val fake = FakePrefs(); val prefs = fake.prefs
        val gov = SearchEngineGovernor(prefs)
        val now = System.currentTimeMillis()
        fake.map["browser_${SearchEngine.BING.id}"] = now + 100L * 24 * 3_600_000L
        assertTrue(gov.viaBrowser(SearchEngine.BING, now))
        assertFalse(gov.viaBrowser(SearchEngine.BING, now + 24 * 3_600_000L + 10_000L))
    }

    @Test
    fun governorBudgetUsesMonotonicClock() {
        val gov = SearchEngineGovernor(FakePrefs().prefs)
        val e = SearchEngine.DUCKDUCKGO // 4 pro Minute, Mindestabstand 7,5 s
        assertEquals(0L, gov.tryAcquire(e, now = 1_000_000L, mono = 100_000L))
        val wait = gov.tryAcquire(e, now = 1_000_000L, mono = 100_000L)
        assertTrue(wait!! > 0L)
        // Wanduhr springt weit zurueck, die monotone Uhr laeuft normal weiter: Platz ist frei
        assertEquals(0L, gov.tryAcquire(e, now = 5L, mono = 108_000L))
    }

    // ---- LlamaEngine ----

    @Test
    fun fallbackChatMlDisablesThinking() {
        val engine = LlamaEngine("")
        val f = LlamaEngine::class.java.getDeclaredField("thinks")
        f.isAccessible = true
        f.setBoolean(engine, true)
        val prompt = engine.formatChatPrompt("Du hilfst bei Waermepumpen.", "Wie gross ist ein Solarspeicher?")
        assertTrue(prompt.endsWith("<think>\n\n</think>\n\n"))
        val plain = engine.formatChatPrompt("Du hilfst bei Waermepumpen.", "Frage", disableThinking = false)
        assertNotEquals(prompt.length, plain.length)
        assertFalse(plain.contains("<think>"))
    }

    @Test
    fun cancelWhenIdleDoesNotTouchNative() {
        // Im Leerlauf darf cancelGeneration weder werfen noch native Aufrufe brauchen
        LlamaEngine("").cancelGeneration()
    }
}
