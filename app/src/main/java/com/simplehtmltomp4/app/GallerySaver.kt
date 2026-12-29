package com.simplehtmltomp4.app

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * Saves finalized MP4 files directly into the Android Gallery using MediaStore.
 */
object GallerySaver {

    private const val GALLERY_FOLDER = "SimpleHtmlToMp4"
    private const val PREFS_NAME = "simple_html_to_mp4_prefs"
    private const val KEY_COUNTER = "export_counter"

    data class SaveResult(val success: Boolean, val displayName: String, val uri: Uri?, val error: String? = null)

    private fun nextFileName(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val next = prefs.getInt(KEY_COUNTER, 1)
        prefs.edit().putInt(KEY_COUNTER, next + 1).apply()
        return String.format("HTML_Animation_%03d.mp4", next)
    }

    fun saveVideoToGallery(context: Context, sourceFile: File): SaveResult {
        if (!sourceFile.exists() || sourceFile.length() == 0L) {
            return SaveResult(false, "", null, "Generated MP4 file is missing or empty.")
        }

        val fileName = nextFileName(context)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/$GALLERY_FOLDER")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                    ?: return SaveResult(false, fileName, null, "Could not create MediaStore entry.")

                resolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(sourceFile).use { input ->
                        input.copyTo(out, bufferSize = 64 * 1024)
                    }
                } ?: return SaveResult(false, fileName, null, "Could not open output stream for Gallery.")

                values.clear()
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)

                SaveResult(true, fileName, uri)
            } else {
                @Suppress("DEPRECATION")
                val moviesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
                val targetDir = File(moviesDir, GALLERY_FOLDER)
                if (!targetDir.exists()) targetDir.mkdirs()
                val dest = File(targetDir, fileName)
                FileInputStream(sourceFile).use { input ->
                    FileOutputStream(dest).use { out ->
                        input.copyTo(out, bufferSize = 64 * 1024)
                    }
                }
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DATA, dest.absolutePath)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.TITLE, fileName)
                }
                val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                SaveResult(true, fileName, uri)
            }
        } catch (e: Exception) {
            SaveResult(false, fileName, null, e.localizedMessage ?: "Failed to save MP4 to Gallery.")
        }
    }
}
