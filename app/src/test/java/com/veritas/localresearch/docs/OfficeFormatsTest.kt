package com.veritas.localresearch.docs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class OfficeFormatsTest {

    private fun zip(vararg files: Pair<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            files.forEach { (name, text) ->
                z.putNextEntry(ZipEntry(name))
                z.write(text.toByteArray(Charsets.UTF_8))
                z.closeEntry()
            }
        }
        return out.toByteArray()
    }

    @Test
    fun pptxSlidesInOrder() {
        fun slide(text: String) = """<p:sld xmlns:p="p" xmlns:a="a"><p:cSld><p:spTree><p:sp><p:txBody>
            <a:p><a:r><a:t>$text</a:t></a:r></a:p></p:txBody></p:sp></p:spTree></p:cSld></p:sld>"""
        val bytes = zip(
            "ppt/presentation.xml" to "<p:presentation xmlns:p=\"p\"/>",
            "ppt/slides/slide10.xml" to slide("Zehnte Folie"),
            "ppt/slides/slide2.xml" to slide("Zweite Folie"),
            "ppt/slides/slide1.xml" to slide("Wärmepumpen im Altbau")
        )
        assertEquals(DocumentParser.Kind.PPTX, DocumentParser.kindOf("vortrag", bytes))
        val p = DocumentParser.parse(DocumentParser.Kind.PPTX, bytes)!!
        assertEquals("Wärmepumpen im Altbau\n\nZweite Folie\n\nZehnte Folie", p.text)
    }

    @Test
    fun pptxFollowsPresentationOrder() {
        fun slide(text: String) = """<p:sld xmlns:p="p" xmlns:a="a"><p:cSld><p:spTree><p:sp><p:txBody>
            <a:p><a:r><a:t>$text</a:t></a:r></a:p></p:txBody></p:sp></p:spTree></p:cSld></p:sld>"""
        val bytes = zip(
            "ppt/presentation.xml" to """<p:presentation xmlns:p="p" xmlns:r="r"><p:sldIdLst>
                <p:sldId id="256" r:id="rId3"/><p:sldId id="257" r:id="rId2"/></p:sldIdLst></p:presentation>""",
            "ppt/_rels/presentation.xml.rels" to """<Relationships xmlns="x">
                <Relationship Id="rId2" Target="slides/slide1.xml"/><Relationship Id="rId3" Target="slides/slide2.xml"/></Relationships>""",
            "ppt/slides/slide1.xml" to slide("Speicher im Keller"),
            "ppt/slides/slide2.xml" to slide("Wärmepumpen im Altbau")
        )
        val p = DocumentParser.parse(DocumentParser.Kind.PPTX, bytes)!!
        assertEquals("Wärmepumpen im Altbau\n\nSpeicher im Keller", p.text)
    }

    @Test
    fun xlsxFollowsWorkbookOrder() {
        val bytes = zip(
            "xl/workbook.xml" to """<workbook xmlns:r="r"><sheets>
                <sheet name="B" sheetId="2" r:id="rId2"/><sheet name="A" sheetId="1" r:id="rId1"/></sheets></workbook>""",
            "xl/_rels/workbook.xml.rels" to """<Relationships>
                <Relationship Id="rId1" Target="/xl/worksheets/sheet1.xml"/><Relationship Id="rId2" Target="worksheets/sheet2.xml"/></Relationships>""",
            "xl/worksheets/sheet1.xml" to """<worksheet><sheetData><row r="1"><c r="A1" t="inlineStr"><is><t>Erstes Blatt</t></is></c></row></sheetData></worksheet>""",
            "xl/worksheets/sheet2.xml" to """<worksheet><sheetData><row r="1"><c r="A1" t="inlineStr"><is><t>Zweites Blatt</t></is></c></row></sheetData></worksheet>"""
        )
        val p = DocumentParser.parse(DocumentParser.Kind.XLSX, bytes)!!
        assertTrue(p.text, p.text.indexOf("Zweites Blatt") in 0 until p.text.indexOf("Erstes Blatt"))
    }

    @Test
    fun xlsxRowsWithHeader() {
        val bytes = zip(
            "xl/workbook.xml" to "<workbook/>",
            "xl/sharedStrings.xml" to "<sst><si><t>Modell</t></si><si><t>Kapazität</t></si><si><t>Speicher A</t></si></sst>",
            "xl/worksheets/sheet1.xml" to """<worksheet><sheetData>
                <row r="1"><c r="A1" t="s"><v>0</v></c><c r="B1" t="s"><v>1</v></c></row>
                <row r="2"><c r="A2" t="s"><v>2</v></c><c r="B2"><v>10</v></c></row>
                <row r="3"><c r="B3"><v>12</v></c></row>
                </sheetData></worksheet>"""
        )
        assertEquals(DocumentParser.Kind.XLSX, DocumentParser.kindOf("daten.xlsx", bytes))
        val p = DocumentParser.parse(DocumentParser.Kind.XLSX, bytes)!!
        assertEquals("Modell: Speicher A; Kapazität: 10\n\nKapazität: 12", p.text)
    }

    @Test
    fun odpSlidesAreRead() {
        val bytes = zip(
            "content.xml" to """<office:document-content xmlns:office="o" xmlns:draw="d" xmlns:text="t"><office:body><office:presentation>
                <draw:page><draw:frame><draw:text-box><text:p>Netzdienliche Speicher</text:p></draw:text-box></draw:frame></draw:page>
                </office:presentation></office:body></office:document-content>"""
        )
        val p = DocumentParser.parse(DocumentParser.kindOf("folien.odp", bytes)!!, bytes)!!
        assertEquals("Netzdienliche Speicher", p.text)
    }

    private fun docxXml(text: String) =
        """<w:document xmlns:w="w"><w:body><w:p><w:r><w:t>$text</w:t></w:r></w:p></w:body></w:document>"""

    /** Uebersprungener Eintrag mit kaputten Deflate-Daten: wird er entpackt, scheitert das ganze Dokument. */
    @Test
    fun skippedEntriesAreNeverInflated() {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            z.putNextEntry(ZipEntry("word/media/bomb.bin"))
            z.write(ByteArray(4 * 1024 * 1024))
            z.closeEntry()
            z.putNextEntry(ZipEntry("word/document.xml"))
            z.write(docxXml("Solarspeicher im Einfamilienhaus").toByteArray())
            z.closeEntry()
        }
        val bytes = out.toByteArray()
        // Erster Deflate-Block ungueltig (BTYPE 11)
        val dataStart = 30 + (bytes[26].toInt() and 0xFF) + (bytes[28].toInt() and 0xFF)
        bytes[dataStart] = 0xFF.toByte()
        assertEquals(DocumentParser.Kind.DOCX, DocumentParser.kindOf("bericht", bytes))
        assertEquals("Solarspeicher im Einfamilienhaus", DocumentParser.parse(DocumentParser.Kind.DOCX, bytes)?.text)
    }

    /** Ohne zentrales Verzeichnis (abgeschnittene Datei) greift der Ersatzweg ueber die lokalen Koepfe. */
    @Test
    fun truncatedZipStillReadable() {
        val full = zip("word/document.xml" to docxXml("Waermepumpe mit Erdsonde"), "docProps/app.xml" to "<Properties/>".repeat(50))
        // Alles ab dem ersten Eintrag des zentralen Verzeichnisses weg
        val firstCd = (0 until full.size - 4).first { i ->
            full[i] == 0x50.toByte() && full[i + 1] == 0x4b.toByte() && full[i + 2] == 0x01.toByte() && full[i + 3] == 0x02.toByte()
        }
        val cut = full.copyOfRange(0, firstCd)
        assertEquals(DocumentParser.Kind.DOCX, DocumentParser.kindOf("bericht", cut))
        assertEquals("Waermepumpe mit Erdsonde", DocumentParser.parse(DocumentParser.Kind.DOCX, cut)?.text)
    }

    @Test
    fun zipPathsIgnoreCase() {
        val bytes = zip("Word/Document.xml" to docxXml("Speicher fuer Balkonkraftwerke"))
        assertEquals(DocumentParser.Kind.DOCX, DocumentParser.kindOf("bericht", bytes))
        assertEquals("Speicher fuer Balkonkraftwerke", DocumentParser.parse(DocumentParser.Kind.DOCX, bytes)?.text)
    }

    @Test
    fun odsRepeatedAndCoveredCells() {
        val bytes = zip(
            "content.xml" to """<office:document-content xmlns:office="o" xmlns:table="t" xmlns:text="x"><office:body><office:spreadsheet>
                <table:table table:name="Tabelle1">
                <table:table-row>
                  <table:table-cell><text:p>Modell</text:p></table:table-cell>
                  <table:table-cell><text:p>Kapazitaet</text:p></table:table-cell>
                  <table:table-cell><text:p>Leistung</text:p></table:table-cell>
                  <table:table-cell><text:p>Preis</text:p></table:table-cell>
                  <table:table-cell table:number-columns-repeated="1020"/>
                </table:table-row>
                <table:table-row>
                  <table:table-cell><text:p>Speicher A</text:p></table:table-cell>
                  <table:table-cell table:number-columns-repeated="2"/>
                  <table:table-cell><text:p>4000 EUR</text:p></table:table-cell>
                  <table:table-cell table:number-columns-repeated="1020"/>
                </table:table-row>
                <table:table-row>
                  <table:table-cell table:number-columns-spanned="2"><text:p>Speicher B</text:p></table:table-cell>
                  <table:covered-table-cell/>
                  <table:table-cell><text:p>5 kW</text:p></table:table-cell>
                  <table:table-cell><text:p>5500 EUR</text:p></table:table-cell>
                </table:table-row>
                </table:table>
                </office:spreadsheet></office:body></office:document-content>"""
        )
        val p = DocumentParser.parse(DocumentParser.kindOf("preise.ods", bytes)!!, bytes)!!
        assertEquals("Modell: Speicher A; Preis: 4000 EUR\n\nModell: Speicher B; Leistung: 5 kW; Preis: 5500 EUR", p.text)
    }

    @Test
    fun xlsxSkipsFuriganaAndReadsBooleans() {
        val bytes = zip(
            "xl/workbook.xml" to "<workbook/>",
            "xl/sharedStrings.xml" to "<sst><si><t>Modell</t></si><si><t>Notstrom</t></si>" +
                "<si><r><t>蓄電池</t></r><rPh sb=\"0\" eb=\"3\"><t>チクデンチ</t></rPh></si></sst>",
            "xl/worksheets/sheet1.xml" to """<worksheet><sheetData>
                <row r="1"><c r="A1" t="s"><v>0</v></c><c r="B1" t="s"><v>1</v></c></row>
                <row r="2"><c r="A2" t="s"><v>2</v></c><c r="B2" t="b"><v>1</v></c></row>
                </sheetData></worksheet>""",
            "docProps/core.xml" to """<cp:coreProperties xmlns:cp="c" xmlns:dc="d" xmlns:dcterms="t"><dc:creator>Example Org</dc:creator>
                <dcterms:created>2024-05-01T00:00:00Z</dcterms:created></cp:coreProperties>"""
        )
        val p = DocumentParser.parse(DocumentParser.Kind.XLSX, bytes)!!
        assertEquals("Modell: 蓄電池; Notstrom: TRUE", p.text)
        assertEquals(listOf("Example Org"), p.authors)
        assertEquals("2024", p.date)
    }

    @Test
    fun pptxLineBreaksAndTables() {
        val bytes = zip(
            "ppt/presentation.xml" to "<p:presentation xmlns:p=\"p\"/>",
            "ppt/slides/slide1.xml" to """<p:sld xmlns:p="p" xmlns:a="a"><p:cSld><p:spTree>
                <p:sp><p:txBody><a:p><a:r><a:t>Waermepumpe</a:t></a:r><a:br/><a:r><a:t>Erdsonde</a:t></a:r></a:p></p:txBody></p:sp>
                <p:graphicFrame><a:graphic><a:graphicData><a:tbl>
                  <a:tr><a:tc><a:txBody><a:p><a:r><a:t>Typ</a:t></a:r></a:p></a:txBody></a:tc><a:tc><a:txBody><a:p><a:r><a:t>JAZ</a:t></a:r></a:p></a:txBody></a:tc></a:tr>
                  <a:tr><a:tc><a:txBody><a:p><a:r><a:t>Sole</a:t></a:r></a:p></a:txBody></a:tc><a:tc><a:txBody><a:p><a:r><a:t>4,5</a:t></a:r></a:p></a:txBody></a:tc></a:tr>
                </a:tbl></a:graphicData></a:graphic></p:graphicFrame>
                </p:spTree></p:cSld></p:sld>"""
        )
        val p = DocumentParser.parse(DocumentParser.Kind.PPTX, bytes)!!
        assertEquals("Waermepumpe\nErdsonde\n\nTyp: Sole; JAZ: 4,5", p.text)
    }

    @Test
    fun webDocumentTypes() {
        assertTrue(DocumentParser.isDocumentContentType("application/vnd.openxmlformats-officedocument.wordprocessingml.document"))
        assertTrue(DocumentParser.isDocumentContentType("text/plain; charset=utf-8"))
        assertTrue("pptx" in DocumentParser.WEB_DOCUMENT_EXTENSIONS)
        assertTrue(!DocumentParser.isDocumentContentType("image/png"))
    }
}
