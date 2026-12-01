package com.veritas.localresearch.scraping

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RunningLinesTest {
    private fun page(i: Int, head: String, body: String) = "$head\n$body\nSolar Handbook\n"

    @Test
    fun repeatedHeadersAndFootersGo() {
        val pages = (0 until 10).map { i ->
            // Kopfzeile mit Seitenzahl (gedruckt = Index + 11), Fusszeile ohne Zahl
            val head = if (i % 2 == 0) "${i + 11} 3 Storage" else "3.2 Batteries ${i + 11}"
            page(i, head, "Paragraph $i explains how a home battery stores surplus energy.")
        }
        val out = PdfTextExtractor.stripRunningLines(pages)
        assertTrue(out.none { "3 Storage" in it || "3.2 Batteries" in it })
        // die erste Fusszeile bleibt, alle weiteren sind weg
        assertEquals(1, out.count { "Solar Handbook" in it })
        assertTrue(out.all { "Paragraph" in it })
    }

    @Test
    fun chapterHeadingsStay() {
        val pages = (0 until 12).map { i ->
            val head = if (i % 4 == 0) "Chapter ${i / 4 + 1}" else "Text"
            "$head\nBody text number $i with enough words to be a sentence.\n"
        }
        val out = PdfTextExtractor.stripRunningLines(pages)
        assertTrue(out[4].startsWith("Chapter 2"))
        assertTrue(out[8].startsWith("Chapter 3"))
    }

    @Test
    fun sparseSectionTitlesStay() {
        // "Exercises" steht einmal je Kapitel oben, im Abstand von fuenf Seiten
        val pages = (0 until 15).map { i -> (if (i % 5 == 4) "Exercises\n" else "") + "Content of page $i about heat pumps.\n" }
        val out = PdfTextExtractor.stripRunningLines(pages)
        assertEquals(3, out.count { it.startsWith("Exercises") })
    }

    @Test
    fun shortDocumentsUntouched() {
        val pages = listOf("A\nx", "A\ny", "A\nz")
        assertEquals(pages, PdfTextExtractor.stripRunningLines(pages))
        assertFalse(PdfTextExtractor.stripRunningLines(pages).isEmpty())
    }
}
