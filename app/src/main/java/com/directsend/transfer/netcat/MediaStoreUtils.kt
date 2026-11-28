package com.directsend.transfer.netcat

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream

object MediaStoreUtils {

    /**
     * Create an output stream in public Downloads directory using MediaStore API on Android 10+ (API 29+)
     * with IS_PENDING = 1 to prevent MediaScanner disk lockups and freezes during write.
     */
    fun createDownloadOutputStream(
        context: Context,
        fileName: String,
        subFolder: String = ""
    ): Pair<Uri, OutputStream>? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val contentValues = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                    put(MediaStore.MediaColumns.MIME_TYPE, getMimeType(fileName))
                    val relativePath = if (subFolder.isBlank()) {
                        Environment.DIRECTORY_DOWNLOADS
                    } else {
                        "${Environment.DIRECTORY_DOWNLOADS}/$subFolder"
                    }
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                    put(MediaStore.MediaColumns.IS_PENDING, 1) // Lock file during download to prevent FUSE sync freezes
                }

                val uri = context.contentResolver.insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    contentValues
                ) ?: return null

                val outputStream = context.contentResolver.openOutputStream(uri) ?: return null
                Pair(uri, outputStream)
            } else {
                // Legacy File system access for API < 29
                val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                val targetFolder = if (subFolder.isBlank()) downloadsDir else File(downloadsDir, subFolder)
                if (!targetFolder.exists()) targetFolder.mkdirs()
                val targetFile = File(targetFolder, fileName)
                val outputStream = FileOutputStream(targetFile)
                Pair(Uri.fromFile(targetFile), outputStream)
            }
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    /**
     * Mark file as completed in MediaStore (IS_PENDING = 0) so MediaScanner indexes it once finished.
     */
    fun finishDownload(context: Context, uri: Uri) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val contentValues = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                context.contentResolver.update(uri, contentValues, null, null)
            } catch (_: Exception) {}
        }
    }

    private fun getMimeType(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "")
        if (ext.isBlank()) return "application/octet-stream"
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext.lowercase())
        return mime ?: "application/octet-stream"
    }
}
