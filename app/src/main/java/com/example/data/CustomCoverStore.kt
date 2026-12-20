package com.example.data

import android.content.Context
import android.net.Uri
import java.io.File

/**
 * Keeps cover images the user picks from the device inside the app's own storage.
 *
 * The system photo picker hands back a content:// URI that only stays readable while the app
 * process is alive. Saving that URI made the new cover appear right away and then fall back to
 * the default after the app was closed and reopened. Copying the picked image into filesDir gives
 * a URI that keeps working across restarts.
 */
object CustomCoverStore {

    private const val COVER_DIR = "custom_covers"
    private const val FILE_PREFIX = "cover_"

    private fun coverDir(context: Context): File {
        val dir = File(context.filesDir, COVER_DIR)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun songKey(songId: String): String = songId.replace(Regex("[^A-Za-z0-9_-]"), "_")

    /**
     * Copies the picked image into app storage and returns the URI to persist,
     * or null when the image could not be read or written.
     */
    fun importPickedCover(context: Context, songId: String, source: Uri): String? {
        val bytes = try {
            context.contentResolver.openInputStream(source)?.use { it.readBytes() }
        } catch (_: Exception) {
            null
        }
        if (bytes == null || bytes.isEmpty()) return null

        return try {
            // A fresh name per pick, so an image cache can never serve the previous cover.
            val target = File(
                coverDir(context),
                FILE_PREFIX + songKey(songId) + "_" + System.currentTimeMillis() + extensionFor(context, source)
            )
            target.writeBytes(bytes)
            removeOlderCovers(context, songId, target.name)
            Uri.fromFile(target).toString()
        } catch (_: Exception) {
            null
        }
    }

    private fun extensionFor(context: Context, source: Uri): String {
        val mime = try {
            context.contentResolver.getType(source)
        } catch (_: Exception) {
            null
        }
        return when (mime?.lowercase()) {
            "image/png" -> ".png"
            "image/webp" -> ".webp"
            "image/heic", "image/heif" -> ".heic"
            "image/gif" -> ".gif"
            else -> ".jpg"
        }
    }

    private fun removeOlderCovers(context: Context, songId: String, keepFileName: String) {
        val prefix = FILE_PREFIX + songKey(songId) + "_"
        coverDir(context).listFiles()?.forEach { file ->
            if (file.name != keepFileName && file.name.startsWith(prefix)) {
                try {
                    file.delete()
                } catch (_: Exception) {
                }
            }
        }
    }
}
