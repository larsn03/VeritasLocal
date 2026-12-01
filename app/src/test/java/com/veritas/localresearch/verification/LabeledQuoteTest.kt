package com.veritas.localresearch.verification

import org.junit.Assert.assertEquals
import org.junit.Test

class LabeledQuoteTest {

    private fun strip(s: String) = DeterministicVerifier.LABELED_QUOTE_REGEX.replace(s, "").trim()

    @Test
    fun englishEvidenceLabelIsRemoved() {
        assertEquals("A battery keeps most of its capacity [1].",
            strip("A battery keeps most of its capacity [1]. Evidence: \"After ten years it holds 70 percent.\"").replace(" .", "."))
    }

    @Test
    fun germanLabelIsRemoved() {
        assertEquals("Der Speicher hält lange [2].", strip("Der Speicher hält lange [2]. Beleg: „Nach zehn Jahren bleiben 70 Prozent.“"))
    }
}
