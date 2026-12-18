package com.example.splatter.util

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/** Save / share helpers for the room plan SVG (Android-facing). */
object RoomPlanExporter {
    private const val TAG = "RoomPlanExporter"

    fun saveSvgToDownloads(
        context: Context,
        svgFile: File,
        scanTitle: String,
        fileNameSuffix: String = "room_plan"
    ): Boolean {
        if (!svgFile.exists()) return false
        return try {
            val safeName = scanTitle.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "room" }
            val safeSuffix = fileNameSuffix.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "room_plan" }
            val displayName = "${safeName}_${safeSuffix}.svg"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                    put(MediaStore.MediaColumns.MIME_TYPE, "image/svg+xml")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Splatter3D")
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return false
                resolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(svgFile).use { input -> input.copyTo(out) }
                }
                true
            } else {
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    "Splatter3D"
                ).apply { mkdirs() }
                FileInputStream(svgFile).use { input ->
                    FileOutputStream(File(dir, displayName)).use { out -> input.copyTo(out) }
                }
                true
            }
        } catch (e: Exception) {
            Log.e(TAG, "Could not save room plan SVG: ${e.message}")
            false
        }
    }

    fun shareSvg(
        context: Context,
        svgFile: File,
        scanTitle: String,
        subjectSuffix: String = "room plan"
    ) {
        if (!svgFile.exists()) {
            Toast.makeText(context, "Room plan file not found", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                svgFile
            )
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "image/svg+xml"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "$scanTitle $subjectSuffix")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(intent, "Share $subjectSuffix"))
        } catch (e: Exception) {
            Log.e(TAG, "Could not share room plan: ${e.message}")
            Toast.makeText(context, "Could not share the room plan", Toast.LENGTH_SHORT).show()
        }
    }
}
