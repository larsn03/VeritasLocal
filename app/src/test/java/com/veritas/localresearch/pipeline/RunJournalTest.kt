package com.veritas.localresearch.pipeline

import com.veritas.localresearch.domain.PlanItem
import com.veritas.localresearch.domain.ResearchPlan
import com.veritas.localresearch.domain.ScrapedDocument
import com.veritas.localresearch.domain.SourceMeta
import com.veritas.localresearch.domain.SourceType
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class RunJournalTest {

    private fun tempDir(): File = Files.createTempDirectory("journal").toFile().resolve("resume")

    private val meta = buildJsonObject { put("question", JsonPrimitive("Wie speichert ein Heimspeicher Solarstrom?")) }

    @Test
    fun stepsSurviveRestartAndRepeatedCallsKeepTheirOrder() = runBlocking {
        val dir = tempDir()
        val first = RunJournal.start(dir, meta)
        var calls = 0
        val a = first.text(first.nextKey("gen", "sys", "usr")) { calls++; "erste Antwort" }
        val b = first.text(first.nextKey("gen", "sys", "usr")) { calls++; "zweite Antwort" }
        assertEquals(2, calls)

        // Halb geschriebene letzte Zeile wie nach einem Absturz
        dir.resolve("steps.jsonl").appendText("{\"k\":\"gen:kaputt")

        val again = RunJournal.open(dir)!!
        assertEquals("Wie speichert ein Heimspeicher Solarstrom?", (again.meta["question"] as JsonPrimitive).content)
        val a2 = again.text(again.nextKey("gen", "sys", "usr")) { calls++; "neu" }
        val b2 = again.text(again.nextKey("gen", "sys", "usr")) { calls++; "neu" }
        val c2 = again.text(again.nextKey("gen", "sys", "usr")) { calls++; "dritte Antwort" }
        assertEquals(listOf(a, b), listOf(a2, b2))
        assertEquals("dritte Antwort", c2)
        assertEquals(3, calls)
    }

    @Test
    fun missingPageIsReplayedNotFetchedAgain() = runBlocking {
        val dir = tempDir()
        val j = RunJournal.start(dir, meta)
        var fetches = 0
        val first: ScrapedDocument? = j.memo(j.nextKey("page", "https://example.org/x"), RunJournal::encodeDoc, RunJournal::decodeDoc) { fetches++; null }
        val again = RunJournal.open(dir)!!
        val second: ScrapedDocument? = again.memo(again.nextKey("page", "https://example.org/x"), RunJournal::encodeDoc, RunJournal::decodeDoc) { fetches++; null }
        assertNull(first); assertNull(second)
        assertEquals(1, fetches)
        assertEquals("page 1/0", again.stats())
        assertEquals(1, again.nextAttempt()); assertEquals(2, RunJournal.open(dir)!!.nextAttempt())
    }

    @Test
    fun onlyRestartsWithoutProgressCount() {
        val dir = tempDir()
        RunJournal.start(dir, meta)
        assertEquals(1, RunJournal.open(dir)!!.nextAttempt())
        assertEquals(2, RunJournal.open(dir)!!.nextAttempt())
        // Neuer Schritt nach dem Neustart: Zaehler beginnt von vorn
        RunJournal.open(dir)!!.let { it.put("gen:a#0", JsonPrimitive("Text")) }
        assertEquals(1, RunJournal.open(dir)!!.nextAttempt())
        assertEquals(2, RunJournal.open(dir)!!.nextAttempt())
        assertEquals(3, RunJournal.open(dir)!!.nextAttempt())
    }

    @Test
    fun documentsPlansAndMissingPagesRoundTrip() {
        val doc = ScrapedDocument("https://example.org/speicher", "example.org", "Speicher", "Ein Speicher nimmt Solarstrom auf.",
            SourceType.WEB, SourceMeta(listOf("A. Beispiel"), "2024", "Beispielseite", "", true), listOf("https://example.org/a" to "Akku"))
        assertEquals(doc, RunJournal.decodeDoc(RunJournal.encodeDoc(doc)))
        assertNull(RunJournal.decodeDoc(RunJournal.encodeDoc(null)))
        val plan = ResearchPlan("Frage", true, listOf(PlanItem("Grundlagen", listOf("Heimspeicher Aufbau"))))
        assertEquals(plan, RunJournal.decodePlan(RunJournal.encodePlan(plan)))
    }

    @Test
    fun discardRemovesEverythingAndIgnoresLateWrites() {
        val dir = tempDir()
        val j = RunJournal.start(dir, meta)
        j.put("x", JsonPrimitive("y"))
        j.discard()
        j.put("z", JsonPrimitive("spaet"))
        assertTrue(!dir.exists())
        assertNull(RunJournal.open(dir))
    }
}
