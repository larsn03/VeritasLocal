package com.veritas.localresearch.scraping

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

class SnowballSourcesTest {

    @Test
    fun wikiReferencesPreferOriginalOverArchiveAndSkipCatalogs() {
        val html = """
            <p>Text<sup><a href="#cite_note-1">[1]</a></sup></p>
            <div class="reflist"><ol class="references">
              <li id="cite_note-1"><span class="reference-text">Erika Beispiel: <a rel="nofollow" class="external text" href="https://web.archive.org/web/2020/https://example.org/speicher.pdf">Speicherstudie</a> (<a rel="nofollow" class="external text" href="https://example.org/speicher.pdf">Original</a>), 2020.</span></li>
              <li id="cite_note-2"><span class="reference-text">Ein Buch. <a href="/wiki/Spezial:ISBN-Suche/123">ISBN 123</a>, <a class="external text" href="https://books.google.de/books?id=x">Google Books</a>.</span></li>
              <li id="cite_note-3"><span class="reference-text"><a class="external text" href="//example.net/netz">Netzausbau</a></span></li>
              <li id="cite_note-4"><span class="reference-text"><a class="external text" href="https://web.archive.org/web/2019/http://tot.example/">Nur Archiv</a></span></li>
            </ol></div>
        """.trimIndent()
        val refs = DirectFactApis.parseWikiReferences(html, 10)
        assertEquals(listOf("https://example.org/speicher.pdf", "https://example.net/netz", "https://web.archive.org/web/2019/http://tot.example/"),
            refs.map { it.url })
        assertEquals("Erika Beispiel: Speicherstudie (Original), 2020.", refs.first().text)
    }

    @Test
    fun openAlexAbstractIsRebuiltInOrder() {
        val el = Json.parseToJsonElement("""{"Heat":[0],"pumps":[1],"move":[2],"heat.":[3,5],"They":[4]}""")
        assertEquals("Heat pumps move heat. They heat.", DirectFactApis.invertedAbstract(el))
    }
}
