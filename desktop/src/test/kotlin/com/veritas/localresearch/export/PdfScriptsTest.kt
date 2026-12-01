package com.veritas.localresearch.export

import android.content.Context
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.rendering.PDFRenderer
import org.apache.pdfbox.text.PDFTextStripper
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import javax.imageio.ImageIO

/** Antworten in Schriften ohne einbettbare Systemschrift duerfen im PDF nicht als Fragezeichen erscheinen. */
class PdfScriptsTest {

    private val samples = listOf(
        "太阳能储能系统可以在夜间使用白天多余的电力。",
        "家庭用蓄電池は昼間の余剰電力を夜に使えます。",
        "가정용 배터리는 낮에 남은 전기를 저녁에 사용합니다.",
        "تخزن البطارية المنزلية فائض الطاقة الشمسية للاستخدام في المساء.",
        "סוללה ביתית אוגרת עודפי חשמל סולארי לשימוש בערב.",
        "घरेलू बैटरी शाम के उपयोग के लिए अतिरिक्त सौर ऊर्जा संग्रहीत करती है।",
        "แบตเตอรี่ในบ้านเก็บพลังงานแสงอาทิตย์ส่วนเกินไว้ใช้ในตอนเย็น",
        "Ein Heimspeicher speichert überschüssigen Solarstrom für den Abend."
    )

    @Test
    fun foreignScriptsAreDrawnNotQuestionMarks() {
        val dir = Files.createTempDirectory("vlpdf").toFile()
        val doc = ExportDocument(
            title = "Speicher 太阳能 تخزين",
            subtitle = "Test",
            tocTitle = "Inhalt",
            bibTitle = "Literatur",
            blocks = listOf(Block.Heading("Abschnitt", "abschnitt1")) + samples.map {
                Block.Paragraph(listOf(Run.Text("$it "), Run.Cite("[1]", listOf("q1"))))
            },
            bibliography = emptyList()
        )
        val bytes = PdfWriter(Context(dir)).write(doc)
        val out = System.getenv("VL_PDF_OUT")?.let(::File)
        out?.writeBytes(bytes)
        PDDocument.load(bytes).use { pdf ->
            val text = PDFTextStripper().getText(pdf)
            assertFalse("Fragezeichen im PDF: $text", text.contains("?"))
            assertTrue(text.contains("Heimspeicher"))
            // Bilder fuer die fremden Schriften vorhanden
            val images = pdf.pages.sumOf { p -> p.resources.xObjectNames.count() }
            assertTrue("zu wenige Bilder: $images", images >= samples.size - 1)
            if (out != null) ImageIO.write(PDFRenderer(pdf).renderImageWithDPI(1, 110f), "png", File(out.path + ".png"))
        }
    }

    @Test
    fun directionFollowsFirstStrongCharacter() {
        assertTrue(PdfWriter.isRtl("  [1] תחזיר"))
        assertTrue(PdfWriter.isRtl("تخزين"))
        assertFalse(PdfWriter.isRtl("1. Speicher تخزين"))
    }
}
