package com.directsend.transfer.netcat

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.documentfile.provider.DocumentFile

data class UriMetadata(
    val name: String,
    val size: Long,
    val lastModified: Long
)

object UriUtils {

    fun calculateTotalUriSize(context: Context, uri: Uri, isDirectory: Boolean): Long {
        if (!isDirectory) {
            val meta = getUriMetadata(context, uri)
            if (meta.size > 0) return meta.size
            // Fallback for single DocumentFile
            return try {
                DocumentFile.fromSingleUri(context, uri)?.length() ?: 0L
            } catch (_: Exception) {
                0L
            }
        }

        // Folder/Directory tree size calculation
        return try {
            val tree = DocumentFile.fromTreeUri(context, uri) ?: return 0L
            calculateTreeSize(tree)
        } catch (_: Exception) {
            0L
        }
    }

    private fun calculateTreeSize(doc: DocumentFile): Long {
        if (!doc.isDirectory) {
            return doc.length()
        }
        var total = 0L
        doc.listFiles().forEach { child ->
            total += if (child.isDirectory) calculateTreeSize(child) else child.length()
        }
        return total
    }

    fun getUriMetadata(context: Context, uri: Uri): UriMetadata {
        var name = "file"
        var size = 0L
        var lastModified = System.currentTimeMillis()

        // 1. Try querying ContentResolver directly for OpenableColumns
        try {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (cursor.moveToFirst()) {
                    if (nameIndex != -1 && !cursor.isNull(nameIndex)) {
                        name = cursor.getString(nameIndex) ?: name
                    }
                    if (sizeIndex != -1 && !cursor.isNull(sizeIndex)) {
                        size = cursor.getLong(sizeIndex)
                    }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // 2. Fallback to DocumentFile if name is default or size is 0
        if (name == "file" || size == 0L) {
            try {
                val doc = DocumentFile.fromSingleUri(context, uri)
                if (doc != null) {
                    doc.name?.let { if (it.isNotBlank()) name = it }
                    val docLen = doc.length()
                    if (docLen > 0) size = docLen
                    val docMod = doc.lastModified()
                    if (docMod > 0) lastModified = docMod
                }
            } catch (e: Exception) {
                // Ignore SecurityException on Samsung MediaProvider
            }
        }

        // 3. Fallback to lastPathSegment
        if (name == "file" || name.isBlank()) {
            uri.lastPathSegment?.let { segment ->
                val cleanName = segment.substringAfterLast('/')
                if (cleanName.isNotBlank()) {
                    name = cleanName
                }
            }
        }

        return UriMetadata(name, size, lastModified)
    }
}
