package com.veritas.localresearch.history

import android.content.Context
import com.veritas.localresearch.domain.RankedChunk
import com.veritas.localresearch.domain.ResearchReport
import com.veritas.localresearch.domain.SourceMeta
import com.veritas.localresearch.domain.SourceType
import com.veritas.localresearch.domain.TextChunk
import com.veritas.localresearch.domain.TrustLevel
import com.veritas.localresearch.domain.UnverifiedNumberSpan
import com.veritas.localresearch.domain.VerifiedClaim
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.file.Files

class HistoryStoreTest {

    private fun report(t: Long): ResearchReport {
        val chunk = TextChunk(3, "https://example.org/a", "example.org", "Solar storage", "Batteries store solar power.", SourceType.WEB,
            floatArrayOf(1f, 2f), SourceMeta(authors = listOf("Anna Beispiel"), date = "2025-06-02"), page = 2, pageEnd = 3, section = "1 Intro")
        return ResearchReport(
            question = "How do solar batteries work?",
            synthesizedAnswer = "Basics\nBatteries store solar power [1].",
            verifiedClaims = listOf(VerifiedClaim(1, "Batteries store solar power", "Batteries store solar power.", chunk, 0.9f, 0..27,
                TrustLevel.MULTI_SOURCE, listOf("example.net"))),
            rejectedClaimCount = 2,
            unverifiedNumbers = listOf(UnverifiedNumberSpan("27", 5..6, "no source")),
            roundsExecuted = 2,
            totalSourcesScraped = 4,
            totalChunksIndexed = 40,
            usedChunks = listOf(RankedChunk(chunk, 1, 0.5f, 2, 0.7f)),
            stageTimings = listOf("Search" to 1200L),
            totalMs = 5000,
            modelName = "test.gguf",
            headingRanges = listOf(0..5),
            wordTarget = 1000,
            createdAt = t
        )
    }

    @Test
    fun reportSurvivesRestart() {
        val dir = Files.createTempDirectory("hist").toFile()
        val store = HistoryStore(Context(dir))
        val r = report(1000L)
        val id = store.add(r)
        store.saveCurrent(HistoryStore.Current("draft question", id))

        val again = HistoryStore(Context(dir))
        assertEquals(1, again.entries.value.size)
        assertEquals(5, again.entries.value[0].words)
        val back = again.load(id)!!
        assertEquals(r.copy(verifiedClaims = emptyList(), usedChunks = emptyList()), back.copy(verifiedClaims = emptyList(), usedChunks = emptyList()))
        assertEquals(r.verifiedClaims[0].chunk.meta, back.verifiedClaims[0].chunk.meta)
        assertEquals(0..27, back.verifiedClaims[0].quoteHighlightRange)
        assertNull(back.verifiedClaims[0].chunk.embedding)
        assertEquals(HistoryStore.Current("draft question", id), again.loadCurrent())

        again.remove(id)
        assertEquals(0, HistoryStore(Context(dir)).entries.value.size)
        dir.deleteRecursively()
    }

    @Test
    fun brokenIndexIsRebuiltFromReports() {
        val dir = Files.createTempDirectory("hist").toFile()
        val store = HistoryStore(Context(dir))
        store.add(report(1000L))
        store.add(report(2000L))
        java.io.File(dir, "history/index.json").writeText("{kaputt")
        val again = HistoryStore(Context(dir))
        assertEquals(listOf("r2000", "r1000"), again.entries.value.map { it.id })
        again.clear()
        assertEquals(0, java.io.File(dir, "history").listFiles()!!.count { it.name.startsWith("r") })
    }
}
