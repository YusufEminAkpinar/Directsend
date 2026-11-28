package com.directsend.transfer.netcat

import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.Date

class SpeedCalculator {
    private var lastTime = System.currentTimeMillis()
    private var lastBytes = 0L
    private var currentSpeedBps = 0.0

    fun update(totalBytes: Long): Double {
        val currentTime = System.currentTimeMillis()
        val timeDiff = (currentTime - lastTime) / 1000.0
        if (timeDiff >= 0.2) {
            val bytesDiff = totalBytes - lastBytes
            currentSpeedBps = if (timeDiff > 0) bytesDiff / timeDiff else 0.0
            lastTime = currentTime
            lastBytes = totalBytes
        }
        return currentSpeedBps
    }
}

object TarUtils {

    private const val BUFFER_SIZE = 256 * 1024 // 256KB buffer for high-speed streaming
    private const val UI_UPDATE_THRESHOLD_BYTES = 1048576L // 1 MB byte threshold for UI updates

    /**
     * Create TAR archive from a single Uri (file) safely using UriUtils metadata.
     */
    fun createTarFromSingleUri(
        context: Context,
        uri: Uri,
        outputStream: OutputStream,
        onProgress: ((bytesWritten: Long, speedBps: Double, currentFileName: String) -> Unit)? = null
    ) {
        val bufferedOut = outputStream as? BufferedOutputStream ?: BufferedOutputStream(outputStream, BUFFER_SIZE)
        val tarOut = TarArchiveOutputStream(bufferedOut)
        tarOut.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
        tarOut.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)

        val meta = UriUtils.getUriMetadata(context, uri)
        val entry = TarArchiveEntry(meta.name)
        if (meta.size > 0) {
            entry.size = meta.size
        }
        entry.modTime = Date(meta.lastModified)

        tarOut.putArchiveEntry(entry)

        var totalBytesWritten = 0L
        var bytesSinceLastUpdate = 0L
        val speedCalc = SpeedCalculator()
        val buffer = ByteArray(BUFFER_SIZE)

        context.contentResolver.openInputStream(uri)?.use { inputStream ->
            val bufferedIn = BufferedInputStream(inputStream, BUFFER_SIZE)
            var read: Int
            while (bufferedIn.read(buffer).also { read = it } != -1) {
                tarOut.write(buffer, 0, read)
                totalBytesWritten += read
                bytesSinceLastUpdate += read
                
                // Update UI based on byte threshold rather than system clock polling
                if (bytesSinceLastUpdate >= UI_UPDATE_THRESHOLD_BYTES) {
                    val speed = speedCalc.update(totalBytesWritten)
                    onProgress?.invoke(totalBytesWritten, speed, meta.name)
                    bytesSinceLastUpdate = 0L
                }
            }
        } ?: throw IllegalStateException("Could not open input stream for $uri")

        val finalSpeed = speedCalc.update(totalBytesWritten)
        onProgress?.invoke(totalBytesWritten, finalSpeed, meta.name)

        tarOut.closeArchiveEntry()
        tarOut.finish()
        tarOut.flush()
        bufferedOut.flush()
    }

    /**
     * Create TAR archive from a list of DocumentFiles (or directory DocumentFile) to an OutputStream.
     */
    fun createTarFromDocumentFiles(
        context: Context,
        documentFiles: List<DocumentFile>,
        outputStream: OutputStream,
        onProgress: ((bytesWritten: Long, speedBps: Double, currentFileName: String) -> Unit)? = null
    ) {
        val bufferedOut = outputStream as? BufferedOutputStream ?: BufferedOutputStream(outputStream, BUFFER_SIZE)
        val tarOut = TarArchiveOutputStream(bufferedOut)
        tarOut.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
        tarOut.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)

        var totalBytesWritten = 0L
        var bytesSinceLastUpdate = 0L
        val speedCalc = SpeedCalculator()
        val buffer = ByteArray(BUFFER_SIZE)

        fun addDocumentFileToTar(treeUri: Uri, docId: String, currentPath: String) {
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
            val projection = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED
            )

            context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val childDocId = cursor.getString(0)
                    val name = cursor.getString(1) ?: "file"
                    val isDir = cursor.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR
                    val size = if (cursor.isNull(3)) 0L else cursor.getLong(3)
                    val modified = if (cursor.isNull(4)) System.currentTimeMillis() else cursor.getLong(4)

                    val childPath = if (currentPath.isEmpty()) name else "$currentPath/$name"

                    if (isDir) {
                        val dirEntryName = if (childPath.endsWith("/")) childPath else "$childPath/"
                        val entry = TarArchiveEntry(dirEntryName)
                        entry.modTime = Date(modified)
                        tarOut.putArchiveEntry(entry)
                        tarOut.closeArchiveEntry()

                        addDocumentFileToTar(treeUri, childDocId, childPath)
                    } else {
                        val entry = TarArchiveEntry(childPath)
                        entry.size = size
                        entry.modTime = Date(modified)
                        tarOut.putArchiveEntry(entry)

                        val childUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childDocId)
                        context.contentResolver.openInputStream(childUri)?.use { inputStream ->
                            // Bypass BufferedInputStream layer completely; we already read in massive 256KB chunks
                            var read: Int
                            while (inputStream.read(buffer).also { read = it } != -1) {
                                tarOut.write(buffer, 0, read)
                                totalBytesWritten += read
                                bytesSinceLastUpdate += read

                                if (bytesSinceLastUpdate >= UI_UPDATE_THRESHOLD_BYTES) {
                                    val speed = speedCalc.update(totalBytesWritten)
                                    onProgress?.invoke(totalBytesWritten, speed, name)
                                    bytesSinceLastUpdate = 0L
                                }
                            }
                        }

                        tarOut.closeArchiveEntry()

                        // Force UI update at the end of every individual file
                        val speed = speedCalc.update(totalBytesWritten)
                        onProgress?.invoke(totalBytesWritten, speed, name)
                        bytesSinceLastUpdate = 0L
                    }
                }
            }
        }

        for (docFile in documentFiles) {
            val name = docFile.name ?: "file"
            val uri = docFile.uri

            if (docFile.isDirectory) {
                val dirEntryName = if (name.endsWith("/")) name else "$name/"
                val entry = TarArchiveEntry(dirEntryName)
                entry.modTime = Date(docFile.lastModified())
                tarOut.putArchiveEntry(entry)
                tarOut.closeArchiveEntry()

                // Android SAF relies on document ID for traversal
                val docId = DocumentsContract.getDocumentId(uri)
                addDocumentFileToTar(uri, docId, name)
            } else {
                val entry = TarArchiveEntry(name)
                entry.size = docFile.length()
                entry.modTime = Date(docFile.lastModified())
                tarOut.putArchiveEntry(entry)

                context.contentResolver.openInputStream(uri)?.use { inputStream ->
                    var read: Int
                    while (inputStream.read(buffer).also { read = it } != -1) {
                        tarOut.write(buffer, 0, read)
                        totalBytesWritten += read
                        bytesSinceLastUpdate += read

                        if (bytesSinceLastUpdate >= UI_UPDATE_THRESHOLD_BYTES) {
                            val speed = speedCalc.update(totalBytesWritten)
                            onProgress?.invoke(totalBytesWritten, speed, name)
                            bytesSinceLastUpdate = 0L
                        }
                    }
                }

                tarOut.closeArchiveEntry()
                val speed = speedCalc.update(totalBytesWritten)
                onProgress?.invoke(totalBytesWritten, speed, name)
                bytesSinceLastUpdate = 0L
            }
        }

        val finalSpeed = speedCalc.update(totalBytesWritten)
        onProgress?.invoke(totalBytesWritten, finalSpeed, "done")

        tarOut.finish()
        tarOut.flush()
        bufferedOut.flush()
    }

    /**
     * Create TAR archive from standard Java File/Directory to an OutputStream.
     */
    fun createTarFromFiles(
        files: List<File>,
        outputStream: OutputStream,
        onProgress: ((bytesWritten: Long, speedBps: Double, currentFileName: String) -> Unit)? = null
    ) {
        val bufferedOut = outputStream as? BufferedOutputStream ?: BufferedOutputStream(outputStream, BUFFER_SIZE)
        val tarOut = TarArchiveOutputStream(bufferedOut)
        tarOut.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
        tarOut.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)

        var totalBytesWritten = 0L
        var bytesSinceLastUpdate = 0L
        val speedCalc = SpeedCalculator()
        val buffer = ByteArray(BUFFER_SIZE)

        fun addFileToTar(file: File, parentPath: String) {
            val name = file.name
            val currentPath = if (parentPath.isEmpty()) name else "$parentPath/$name"

            if (file.isDirectory) {
                val dirEntryName = if (currentPath.endsWith("/")) currentPath else "$currentPath/"
                val entry = TarArchiveEntry(file, dirEntryName)
                tarOut.putArchiveEntry(entry)
                tarOut.closeArchiveEntry()

                file.listFiles()?.forEach { child ->
                    addFileToTar(child, currentPath)
                }
            } else {
                val entry = TarArchiveEntry(file, currentPath)
                tarOut.putArchiveEntry(entry)

                FileInputStream(file).use { inputStream ->
                    var read: Int
                    while (inputStream.read(buffer).also { read = it } != -1) {
                        tarOut.write(buffer, 0, read)
                        totalBytesWritten += read
                        bytesSinceLastUpdate += read
                        
                        if (bytesSinceLastUpdate >= UI_UPDATE_THRESHOLD_BYTES) {
                            val speed = speedCalc.update(totalBytesWritten)
                            onProgress?.invoke(totalBytesWritten, speed, name)
                            bytesSinceLastUpdate = 0L
                        }
                    }
                }

                tarOut.closeArchiveEntry()
                
                // Force UI update at the end of every individual file within the folder
                val speed = speedCalc.update(totalBytesWritten)
                onProgress?.invoke(totalBytesWritten, speed, name)
                bytesSinceLastUpdate = 0L
            }
        }

        for (file in files) {
            addFileToTar(file, "")
        }

        val finalSpeed = speedCalc.update(totalBytesWritten)
        onProgress?.invoke(totalBytesWritten, finalSpeed, "done")

        tarOut.finish()
        tarOut.flush()
        bufferedOut.flush()
    }

    /**
     * Extract TAR stream directly to standard Downloads folder at maximum native File I/O speed.
     * Bypasses SAF Binder IPC overhead during streaming to prevent TCP Zero-Window stalls.
     */
    fun extractTarToMediaStoreDownloads(
        context: Context,
        inputStream: InputStream,
        onProgress: ((bytesExtracted: Long, speedBps: Double, currentFileName: String) -> Unit)? = null
    ) {
        val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        extractTarToFile(context, inputStream, downloadsDir, onProgress)
    }

    /**
     * Extract a TAR stream to a target Directory DocumentFile (Android SAF or File).
     */
    fun extractTarToDocumentFile(
        context: Context,
        inputStream: InputStream,
        targetDir: DocumentFile,
        onProgress: ((bytesExtracted: Long, speedBps: Double, currentFileName: String) -> Unit)? = null
    ) {
        val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val fileDir = if (targetDir.uri.scheme == "file" || targetDir.uri.path?.startsWith("/storage/") == true) {
            File(targetDir.uri.path ?: downloadsDir.path)
        } else {
            downloadsDir
        }
        extractTarToFile(context, inputStream, fileDir, onProgress)
    }

    fun extractTarToFile(
        inputStream: InputStream,
        targetDir: File,
        onProgress: ((bytesExtracted: Long, speedBps: Double, currentFileName: String) -> Unit)? = null
    ) {
        extractTarToFile(null, inputStream, targetDir, onProgress)
    }

    /**
     * High-speed Direct File extraction for standard Java File directory.
     * Triggers single MediaScanner scan upon 100% completion so files appear in Gallery/Files app.
     */
    fun extractTarToFile(
        context: Context?,
        inputStream: InputStream,
        targetDir: File,
        onProgress: ((bytesExtracted: Long, speedBps: Double, currentFileName: String) -> Unit)? = null
    ) {
        val bufferedIn = if (inputStream is BufferedInputStream) inputStream else BufferedInputStream(inputStream, BUFFER_SIZE)
        val tarIn = TarArchiveInputStream(bufferedIn)
        var totalBytesExtracted = 0L
        var bytesSinceLastUpdate = 0L
        val speedCalc = SpeedCalculator()
        val buffer = ByteArray(BUFFER_SIZE)

        if (!targetDir.exists()) {
            targetDir.mkdirs()
        }

        val createdFiles = mutableListOf<File>()

        try {
            var entry = tarIn.nextEntry
            // Compare against the canonical dir WITH a trailing separator so that
            // "/sdcard/Download" cannot be bypassed by a sibling like
            // "/sdcard/DownloadEvil" (prefix match without separator).
            val canonicalTargetDirPath = targetDir.canonicalPath
            val canonicalTargetPrefix = canonicalTargetDirPath + File.separator
            while (entry != null) {
                // SECURITY PATCH: Prevent Path Traversal Attack (Zip Slip / Tar Slip)
                val outFile = File(targetDir, entry.name)
                val canonicalOutFilePath = outFile.canonicalPath
                if (canonicalOutFilePath != canonicalTargetDirPath &&
                    !canonicalOutFilePath.startsWith(canonicalTargetPrefix)
                ) {
                    throw SecurityException("Malicious path traversal detected: ${entry.name}")
                }

                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    // Only register a file for error-cleanup if WE created it; never
                    // delete a pre-existing file that this archive overwrote.
                    if (!outFile.exists()) {
                        createdFiles.add(outFile)
                    }

                    // Do NOT allocate a new BufferedOutputStream inside the while loop!
                    // FileOutputStream is fast enough natively when passed our 256KB byte array buffer directly.
                    FileOutputStream(outFile).use { out ->
                        var read: Int
                        while (tarIn.read(buffer).also { read = it } != -1) {
                            out.write(buffer, 0, read)
                            totalBytesExtracted += read
                            bytesSinceLastUpdate += read
                            
                            if (bytesSinceLastUpdate >= UI_UPDATE_THRESHOLD_BYTES) {
                                val speed = speedCalc.update(totalBytesExtracted)
                                onProgress?.invoke(totalBytesExtracted, speed, entry.name)
                                bytesSinceLastUpdate = 0L
                            }
                        }
                        out.flush()
                    }
                    
                    // Force UI update at the end of every individual file within the folder
                    val speed = speedCalc.update(totalBytesExtracted)
                    onProgress?.invoke(totalBytesExtracted, speed, entry.name)
                    bytesSinceLastUpdate = 0L
                }
                entry = tarIn.nextEntry
            }

            val finalSpeed = speedCalc.update(totalBytesExtracted)
            onProgress?.invoke(totalBytesExtracted, finalSpeed, "done")

            // Scan extracted files into MediaStore after completion
            if (context != null && createdFiles.isNotEmpty()) {
                val paths = createdFiles.map { it.absolutePath }.toTypedArray()
                MediaScannerConnection.scanFile(context.applicationContext, paths, null, null)
            }
        } catch (e: Throwable) {
            // Delete partial java files upon cancellation or error
            for (file in createdFiles) {
                try {
                    if (file.exists()) file.delete()
                } catch (_: Exception) {}
            }
            throw e
        }
    }
}
