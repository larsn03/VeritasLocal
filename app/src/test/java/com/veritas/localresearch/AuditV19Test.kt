package com.veritas.localresearch

import com.veritas.localresearch.domain.SourceType
import com.veritas.localresearch.domain.TextChunk
import com.veritas.localresearch.domain.TrustLevel
import com.veritas.localresearch.domain.VerifiedClaim
import com.veritas.localresearch.settings.AppSettings
import com.veritas.localresearch.verification.DeterministicVerifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Befunde der Pruefung nach 1.9.0. */
class AuditV19Test {

    @Test
    fun subclauseWithInsertionOrBracketIsNotFlagged() {
        assertFalse(DeterministicVerifier.verbNotFinal("Es zeigt sich, dass die neue Solaranlage, die 2024 gebaut wurde, Strom spart [1]."))
        assertFalse(DeterministicVerifier.verbNotFinal("Man erwartet, dass der Verbrauch (in TWh) steigt [1]."))
        assertFalse(DeterministicVerifier.verbNotFinal("Laut Anna Weil bietet ein Speicher Vorteile für den Abend [1]."))
        assertTrue(DeterministicVerifier.verbNotFinal("Der Speicher sorgt dafür, dass Strom fließt ins Netz [1]."))
    }

    @Test
    fun labeledQuoteNeedsColonOrBrackets() {
        val r = DeterministicVerifier.LABELED_QUOTE_REGEX
        assertFalse(r.containsMatchIn("Die Energiequelle „Sonne“ liefert tagsüber Strom."))
        assertFalse(r.containsMatchIn("Die Quelle „Energiebericht 2025“ zeigt steigende Werte."))
        assertTrue(r.containsMatchIn("Speicher helfen (Zitat: „Ein Speicher speichert Solarstrom.“) im Alltag."))
        assertTrue(r.containsMatchIn("Beleg: „Ein Speicher speichert Solarstrom.“"))
    }

    @Test
    fun keyIsBoundToSchemeHostAndPort() {
        assertEquals("https://api.example.org:443", AppSettings.originOf("https://api.example.org/v1"))
        assertEquals("http://my_server.local:8080", AppSettings.originOf("http://my_server.local:8080/v1"))
        assertNull(AppSettings.originOf("api.example.org"))
        val typedFirst = AppSettings(endpointUrl = "", endpointKey = "k", endpointModel = "m")
        assertEquals("", typedFirst.copy(endpointUrl = "https://api.example.org/v1").endpoint.apiKey)
        val bound = typedFirst.copy(endpointUrl = "https://api.example.org/v1").withBoundKey()
        assertEquals("k", bound.endpoint.apiKey)
        assertEquals("", bound.copy(endpointUrl = "https://other.example.net/v1").endpoint.apiKey)
        assertEquals("", bound.copy(endpointUrl = "http://api.example.org/v1").endpoint.apiKey)
    }

    @Test
    fun leadingZeroIsDecimalNotThousands() {
        val text = "Der Wirkungsgrad liegt bei 0.500 im Mittel."
        val chunk = TextChunk(1, "https://example.org", "example.org", "Speicher", "Der Wirkungsgrad liegt bei 0,5 im Mittel.", SourceType.WEB)
        val vc = VerifiedClaim(1, text, text, chunk, 1f, null, TrustLevel.SINGLE_SOURCE, emptyList())
        val flagged = DeterministicVerifier().detectUnverifiedNumbers("$text [1]", listOf(vc))
        assertTrue(flagged.toString(), flagged.none { it.text.contains("0.500") })
    }

    @Test
    fun longChineseParagraphIsNoHeading() {
        val para = "家用储能电池可以在白天储存多余的太阳能电力并在夜间使用这样可以减少从电网购买的电量同时提高自发自用率"
        val src = "家用储能电池可以在白天储存多余的太阳能电力，并在夜间使用。"
        val vc = VerifiedClaim(1, src, src, TextChunk(1, "https://example.org", "example.org", "储能", src, SourceType.WEB),
            1f, null, TrustLevel.SINGLE_SOURCE, emptyList())
        val out = DeterministicVerifier().groundAnswer("$para\n$src [1]", listOf(vc))
        assertFalse(out, out.contains("## $para"))
    }
}
