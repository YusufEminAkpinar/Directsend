package com.directsend.transfer

import com.directsend.transfer.netcat.TarUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

class TarUtilsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun testCreateAndExtractTarArchive() {
        // Create source folder with files
        val sourceDir = tempFolder.newFolder("source")
        val file1 = File(sourceDir, "hello.txt")
        file1.writeText("Hello Netcat Android!")

        val subDir = File(sourceDir, "subfolder")
        subDir.mkdir()
        val file2 = File(subDir, "data.bin")
        file2.writeBytes(byteArrayOf(1, 2, 3, 4, 5))

        // Compress to TAR stream
        val tarOutputStream = ByteArrayOutputStream()
        TarUtils.createTarFromFiles(
            files = listOf(sourceDir),
            outputStream = tarOutputStream
        )

        val tarBytes = tarOutputStream.toByteArray()
        assertTrue("TAR archive should contain bytes", tarBytes.isNotEmpty())

        // Extract TAR stream to target directory
        val targetDir = tempFolder.newFolder("target")
        TarUtils.extractTarToFile(
            inputStream = ByteArrayInputStream(tarBytes),
            targetDir = targetDir
        )

        // Verify extracted files match original structure
        val extractedSourceDir = File(targetDir, "source")
        assertTrue("Extracted source dir should exist", extractedSourceDir.exists())

        val extractedFile1 = File(extractedSourceDir, "hello.txt")
        assertTrue("Extracted hello.txt should exist", extractedFile1.exists())
        assertEquals("Hello Netcat Android!", extractedFile1.readText())

        val extractedSubDir = File(extractedSourceDir, "subfolder")
        assertTrue("Extracted subfolder should exist", extractedSubDir.exists())

        val extractedFile2 = File(extractedSubDir, "data.bin")
        assertTrue("Extracted data.bin should exist", extractedFile2.exists())
        assertEquals(5, extractedFile2.readBytes().size)
    }
}
