package com.veritas.localresearch.docs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class TableTest {
    @Test
    fun rowsCarryColumnNames() {
        val rows = DocumentParser.tableRows(listOf(
            listOf("Model", "Capacity", "Price"),
            listOf("Battery A", "10 kWh", "4,000 EUR"),
            listOf("Battery B", "", "5,500 EUR"),
        ))
        assertEquals(listOf("Model: Battery A; Capacity: 10 kWh; Price: 4,000 EUR", "Model: Battery B; Price: 5,500 EUR"), rows)
    }

    @Test
    fun numericFirstRowIsNoHeader() {
        val rows = DocumentParser.tableRows(listOf(listOf("2024", "12"), listOf("2025", "15")))
        assertEquals(listOf("2024 | 12", "2025 | 15"), rows)
    }

    @Test
    fun crossTabWithEmptyCorner() {
        val rows = DocumentParser.tableRows(listOf(
            listOf("", "Summer", "Winter"),
            listOf("Air source", "3.8", "2.6"),
            listOf("Ground source", "4.6", "4.1"),
        ))
        assertEquals(listOf("Air source; Summer: 3.8; Winter: 2.6", "Ground source; Summer: 4.6; Winter: 4.1"), rows)
    }

    @Test
    fun htmlTableBecomesRows() {
        val html = "<html><body><p>Heat pumps compared.</p><table><tr><th>Type</th><th>Efficiency</th></tr>" +
            "<tr><td>Air source</td><td>3.2</td></tr><tr><td>Ground source</td><td>4.1</td></tr></table></body></html>"
        val text = DocumentParser.parse(DocumentParser.Kind.HTML, html.toByteArray())!!.text
        assertEquals("Heat pumps compared.\n\nType: Air source; Efficiency: 3.2\n\nType: Ground source; Efficiency: 4.1", text)
    }

    @Test
    fun layoutTableStaysProse() {
        val long = "Insulation lowers the heating demand of older buildings. ".repeat(10)
        val html = "<html><body><table><tr><td>$long</td><td>Menu</td></tr></table></body></html>"
        val text = DocumentParser.parse(DocumentParser.Kind.HTML, html.toByteArray())!!.text
        assertTrue(text.startsWith("Insulation lowers"))
        assertTrue("|" !in text)
    }

    @Test
    fun docxTableBecomesRows() {
        val body = "<w:p><w:r><w:t>Storage overview</w:t></w:r></w:p>" +
            "<w:tbl><w:tr><w:tc><w:p><w:r><w:t>Model</w:t></w:r></w:p></w:tc><w:tc><w:p><w:r><w:t>Capacity</w:t></w:r></w:p></w:tc></w:tr>" +
            "<w:tr><w:tc><w:p><w:r><w:t>Battery A</w:t></w:r></w:p></w:tc><w:tc><w:p><w:r><w:t>10 </w:t></w:r><w:r><w:t>kWh</w:t></w:r></w:p></w:tc></w:tr></w:tbl>"
        val xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">" +
            "<w:body>$body</w:body></w:document>"
        val bytes = ByteArrayOutputStream().also { bo ->
            ZipOutputStream(bo).use { z -> z.putNextEntry(ZipEntry("word/document.xml")); z.write(xml.toByteArray()); z.closeEntry() }
        }.toByteArray()
        val text = DocumentParser.parse(DocumentParser.Kind.DOCX, bytes)!!.text
        assertEquals("Storage overview\n\nModel: Battery A; Capacity: 10 kWh", text)
    }

    @Test
    fun csvWithQuotes() {
        val text = DocumentParser.csv("Model;Note\n\"Battery A\";\"cheap; small\"\nBattery B;\"says \"\"quiet\"\"\"\n")
        assertEquals("Model: Battery A; Note: cheap; small\n\nModel: Battery B; Note: says \"quiet\"", text)
    }
}
