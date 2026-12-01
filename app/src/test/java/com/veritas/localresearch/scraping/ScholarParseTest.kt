package com.veritas.localresearch.scraping

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScholarParseTest {

    private val page = """
        <html><body><div id="gs_res_ccl_mid">
          <div class="gs_r gs_or gs_scl" data-cid="a1">
            <div class="gs_ggs gs_fl"><div class="gs_ggsd"><div class="gs_or_ggsm"><a href="https://example.org/files/speicher.pdf"><span class="gs_ctg2">[PDF]</span> example.org</a></div></div></div>
            <div class="gs_ri">
              <h3 class="gs_rt"><a href="https://journal.example.com/article/42">Battery storage in residential buildings</a></h3>
              <div class="gs_a">E Beispiel, M Muster - Energy and Buildings, 2021 - example.com</div>
              <div class="gs_rs">Residential batteries keep most of their capacity after ten years of operation …</div>
              <div class="gs_fl"><a href="/scholar?cites=123&amp;as_sdt=2005&amp;hl=en">Cited by 57</a> <a href="/scholar?q=related:x">Related articles</a></div>
            </div>
          </div>
          <div class="gs_r gs_or gs_scl" data-cid="a2">
            <div class="gs_ri">
              <h3 class="gs_rt"><span class="gs_ctu">[CITATION]</span> Grid services from home storage</h3>
              <div class="gs_a">A Autor - 2019</div>
            </div>
          </div>
          <div class="gs_r gs_or gs_scl" data-cid="a3">
            <div class="gs_ri">
              <h3 class="gs_rt"><span class="gs_ctc"><span class="gs_ct1">[BOOK]</span></span> <a href="https://books.example.net/storage">Energy storage handbook</a></h3>
              <div class="gs_a">B Buch - 2018</div>
            </div>
          </div>
        </div></body></html>
    """.trimIndent()

    @Test
    fun hitsWithFileAndCitedBy() {
        val hits = SearchEngine.parseScholar(page, "https://scholar.google.com/scholar?q=x", 10)
        assertEquals(listOf("Battery storage in residential buildings", "Energy storage handbook"), hits.map { it.title })
        val first = hits.first()
        assertEquals("https://journal.example.com/article/42", first.url)
        assertEquals("https://example.org/files/speicher.pdf", first.fileUrl)
        assertEquals("https://scholar.google.com/scholar?cites=123&as_sdt=2005&hl=en", first.citedByUrl)
        assertTrue(first.byline.startsWith("E Beispiel"))
    }

    @Test
    fun verifyPageCountsAsChallenge() {
        val verify = "<html lang=\"de\"><head><title>Verifying...</title></head><body><h1>Verifying your request...</h1></body></html>"
        assertTrue(SearchEngine.isChallenge(200, verify))
        assertFalse(SearchEngine.isChallenge(200, page))
    }

    @Test
    fun scholarUsesGoogleLanguageCodes() {
        fun url(code: String) = SearchEngine.SCHOLAR.buildUrl("x", "",
            com.veritas.localresearch.domain.LanguageDetector.Language(code, code, "", ""))!!
        assertTrue(url("he").endsWith("&hl=iw&lr=lang_iw"))
        assertTrue(url("nb").endsWith("&hl=no&lr=lang_no"))
        assertTrue(url("zh").endsWith("&hl=zh-CN&lr=lang_zh-CN"))
        assertTrue(url("de").endsWith("&hl=de&lr=lang_de"))
        assertTrue(url("en").endsWith("&hl=en"))
    }

    @Test
    fun privateTargetsAreRejectedAfterResolving() {
        assertFalse(SsrfGuard.resolvesToPublic("http://127.0.0.1/admin"))
        assertFalse(SsrfGuard.resolvesToPublic("http://localhost:8080/"))
        assertFalse(SsrfGuard.resolvesToPublic("file:///etc/passwd"))
    }

    @Test
    fun scholarStaysOutOfWebRotation() {
        assertFalse(SearchEngine.SCHOLAR.inWebRotation)
        assertTrue(SearchEngine.SCHOLAR.isHtml)
        assertTrue(SearchEngine.SCHOLAR.buildUrl("Wärmepumpe", "", null)!!.startsWith("https://scholar.google.com/scholar?q=W%C3%A4rmepumpe"))
    }
}
