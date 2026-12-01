package com.veritas.localresearch.verification

import org.junit.Assert.assertEquals
import org.junit.Test

class QuoteSpanTest {

    /** Zwei kurze Zitate in verschiedenen Absaetzen sind kein langes Zitat dazwischen. */
    @Test
    fun inlineQuoteStaysInParagraph() {
        val text = "The tool calls \"Init()\" first.\n\n## Next chapter\nA long paragraph about the solar storage example. It names \"Web\" later."
        assertEquals(0, DeterministicVerifier.INLINE_QUOTE_REGEX.findAll(text).count())
        assertEquals(1, DeterministicVerifier.INLINE_QUOTE_REGEX.findAll("He said \"the storage lasts for about ten years\" in it.").count())
    }
}
