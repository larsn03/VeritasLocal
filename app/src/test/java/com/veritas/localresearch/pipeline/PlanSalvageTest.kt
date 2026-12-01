package com.veritas.localresearch.pipeline

import org.junit.Assert.assertEquals
import org.junit.Test

class PlanSalvageTest {

    @Test
    fun truncatedPlanKeepsCompleteChapters() {
        val out = """{
  "chapters": [
   {"title": "Grundlagen der Solarspeicher", "queries": ["Solarspeicher Aufbau", "Solarspeicher \"Lithium\" Zellen"]},
   {"title": "Speicher im Winter", "queries": [
      	]
   },
   {"title": "Netzdienlicher Betrieb", "queries": ["Solarspeicher Netz"]},
   {"title": "Kosten und Förder"""
        val (chapters, en) = DeepResearchEngine.salvagePlanParts(out)
        assertEquals(listOf("Grundlagen der Solarspeicher", "Speicher im Winter", "Netzdienlicher Betrieb"), chapters.map { it.first })
        assertEquals(listOf("Solarspeicher Aufbau", "Solarspeicher \"Lithium\" Zellen"), chapters[0].second)
        assertEquals(emptyList<String>(), chapters[1].second)
        assertEquals("", en)
    }

    @Test
    fun enQueryIsRead() {
        val (_, en) = DeepResearchEngine.salvagePlanParts("""{"chapters": [], "en_query": "home battery winter"""" + "}")
        assertEquals("home battery winter", en)
    }
}
