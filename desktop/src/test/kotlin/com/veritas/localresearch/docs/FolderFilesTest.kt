package com.veritas.localresearch.docs

import android.content.Context
import android.net.Uri
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Test

class FolderFilesTest {
    @Test
    fun listsSupportedFilesRecursivelyAndSkipsHidden() {
        val root = Files.createTempDirectory("vlfolder").toFile()
        try {
            File(root, "b-notes.md").writeText("x")
            File(root, "A-report.PDF").writeText("x")
            File(root, "picture.png").writeText("x")
            File(root, "program.exe").writeText("x")
            File(root, ".hidden.txt").writeText("x")
            File(root, "sub/deeper").mkdirs()
            File(root, "sub/deeper/c-book.epub").writeText("x")
            File(root, ".git").mkdirs()
            File(root, ".git/config.txt").writeText("x")

            val names = FolderFiles.list(Context(root), Uri.fromFile(root)).map { it.name }
            assertEquals(listOf("A-report.PDF", "b-notes.md", "c-book.epub", "picture.png"), names)
            assertEquals(2, FolderFiles.list(Context(root), Uri.fromFile(root), max = 2).size)
        } finally {
            root.deleteRecursively()
        }
    }
}
