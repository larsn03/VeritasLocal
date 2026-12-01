package com.veritas.localresearch.domain

import com.veritas.localresearch.pipeline.DeepResearchEngine
import org.junit.Assert.assertEquals
import org.junit.Test

class TopicOfTest {

    @Test
    fun taskWordingIsNoSearchTopic() {
        assertEquals("solar storage in examplegame.io",
            DeepResearchEngine.topicOf("write me a detailed analysis about solar storage in examplegame.io"))
        assertEquals("heat pumps", DeepResearchEngine.topicOf("Could you please write a short, scientific essay on heat pumps?"))
        assertEquals("how heat pumps work", DeepResearchEngine.topicOf("Explain how heat pumps work"))
        assertEquals("Solarspeicher im Winter", DeepResearchEngine.topicOf("Schreibe mir eine ausführliche wissenschaftliche Arbeit über Solarspeicher im Winter"))
        assertEquals("Solarspeicher", DeepResearchEngine.topicOf("Schreibe eine Abschlussarbeit zu Solarspeicher"))
        assertEquals("heat pumps", DeepResearchEngine.topicOf("write a research paper on heat pumps"))
        assertEquals("Wie effizient sind Wärmepumpen", DeepResearchEngine.topicOf("Wie effizient sind Wärmepumpen?"))
    }

    @Test
    fun shortEnglishRequestIsEnglish() {
        assertEquals("en", LanguageDetector.detect("write me a detailed analysis about solar storage in examplegame.io")?.code)
        assertEquals("de", LanguageDetector.detect("Schreibe mir eine Analyse über Solarspeicher")?.code)
    }
}
