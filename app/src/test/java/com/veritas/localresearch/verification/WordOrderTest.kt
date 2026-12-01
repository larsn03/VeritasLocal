package com.veritas.localresearch.verification

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WordOrderTest {

    @Test
    fun mainClauseOrderAfterDassIsFlagged() {
        assertTrue(DeterministicVerifier.verbNotFinal("Der Speicher sorgt dafür, dass Strom fließt ins Netz [1]."))
        assertTrue(DeterministicVerifier.verbNotFinal("Er lohnt sich, weil der Speicher spart viel Geld [2]."))
    }

    @Test
    fun listIntroWithoutItemsIsDropped() {
        val vc = com.veritas.localresearch.domain.VerifiedClaim(1, "Ein Speicher hat Vorteile", "Ein Speicher bietet Vorteile.",
            com.veritas.localresearch.domain.TextChunk(1, "https://example.org", "example.org", "Speicher",
                "Ein Speicher bietet Vorteile. Ein Heimspeicher speichert Solarstrom für den Abend.",
                com.veritas.localresearch.domain.SourceType.WEB, null), 1f, null,
            com.veritas.localresearch.domain.TrustLevel.SINGLE_SOURCE, emptyList())
        val out = DeterministicVerifier().groundAnswer(
            "Ein Heimspeicher speichert Solarstrom für den Abend [1]. Ein Speicher bietet zahlreiche Vorteile: [1].", listOf(vc))
        assertFalse(out, out.contains("Vorteile:"))
        assertTrue(out, out.contains("Heimspeicher"))
    }

    @Test
    fun chineseCitationSitsBeforeFullStop() {
        val text = "家用储能电池可以在白天储存多余的太阳能电力，并在夜间使用。"
        val vc = com.veritas.localresearch.domain.VerifiedClaim(1, text, text,
            com.veritas.localresearch.domain.TextChunk(1, "https://example.org", "example.org", "储能", text,
                com.veritas.localresearch.domain.SourceType.WEB, null), 1f, null,
            com.veritas.localresearch.domain.TrustLevel.SINGLE_SOURCE, emptyList())
        val out = DeterministicVerifier().groundAnswer("家用储能电池可以在白天储存多余的太阳能电力，并在夜间使用。 [1].", listOf(vc))
        assertFalse(out, out.contains("。 [1]") || out.endsWith("]."))
        assertTrue(out, out.contains("[1]。"))
    }

    @Test
    fun correctSubclausesStay() {
        assertFalse(DeterministicVerifier.verbNotFinal("Der Speicher sorgt dafür, dass Strom abends ins Netz fließt [1]."))
        assertFalse(DeterministicVerifier.verbNotFinal("Es zeigt sich, dass ein Speicher mehr verbraucht als ein Kühlschrank [1]."))
        assertFalse(DeterministicVerifier.verbNotFinal("A home battery stores surplus solar power [1]."))
        assertFalse(DeterministicVerifier.verbNotFinal("Viele meinen, dass 10 kWh reichen [1]."))
    }
}
