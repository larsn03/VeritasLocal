package com.veritas.localresearch

import com.veritas.localresearch.domain.SourceType
import com.veritas.localresearch.domain.TextChunk
import com.veritas.localresearch.domain.TrustLevel
import com.veritas.localresearch.domain.VerifiedClaim
import com.veritas.localresearch.export.BibEntry
import com.veritas.localresearch.export.CiteLang
import com.veritas.localresearch.export.Citations
import com.veritas.localresearch.export.CitationStyle
import com.veritas.localresearch.export.DocxWriter
import com.veritas.localresearch.verification.DeterministicVerifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class AuditV191UiTest {

    private fun claim(i: Int, url: String, text: String, type: SourceType = SourceType.WEB, page: Int = 0) = VerifiedClaim(
        i, text, text, TextChunk(i, url, "example.org", "Solar storage", text, type, page = page),
        1f, null, TrustLevel.SINGLE_SOURCE, emptyList()
    )

    @Test
    fun ieeeWithoutSiteHasNoDoubleComma() {
        val e = BibEntry(1, listOf("Anna Beispiel"), "", "2020-01-01", "Heat pumps", "", "https://example.org/hp",
            LocalDate.of(2024, 1, 1), isPdf = false, isWiki = false)
        val text = Citations.reference(e, CitationStyle.IEEE, CiteLang(false)).joinToString("") { it.text }
        assertFalse(text, text.contains(", ,"))
        assertFalse(text, text.contains(",,"))
    }

    @Test
    fun negativeAmountWithCurrencySignIsAccepted() {
        val c = claim(1, "https://example.org/a", "The solar storage project reported a result of -\$500 in 2020.")
        val spans = DeterministicVerifier().detectUnverifiedNumbers("The project reported -\$500 in 2020 [1].", listOf(c))
        assertTrue(spans.toString(), spans.none { it.text.contains("500") })
    }

    @Test
    fun localPdfPagesKeepSeparateCitationNumbers() {
        val a = claim(1, "file:///doc.pdf", "Battery storage costs fell.", SourceType.LOCAL, page = 1)
        val b = claim(2, "file:///doc.pdf", "Heat pumps spread widely.", SourceType.LOCAL, page = 7)
        val (_, kept) = DeterministicVerifier().keepCitedOnly("Costs fell [1]. Pumps spread [2].", listOf(a, b))
        assertEquals(listOf(1, 2), kept.map { it.citationIndex })
        assertEquals(listOf(1, 7), kept.map { it.chunk.page })
    }

    @Test
    fun externalUrlWithLineBreakIsCleaned() {
        assertEquals("https://example.org/ab", DocxWriter.safeExternalUrl("https://example.org/a\r\nb"))
        assertNull(DocxWriter.safeExternalUrl("javascript:alert(1)"))
    }
}
