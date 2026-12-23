package com.example.data

import android.content.ContentValues
import android.content.Context
import android.content.IntentSender
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.max

/**
 * Changes the real audio file of a song: its name on the device and the title, artist and cover
 * written inside the file itself, so both travel with it when it is shared (WhatsApp, Telegram,
 * Bluetooth...) instead of staying inside the app.
 *
 * The rename goes through MediaStore. For a file the app did not create, Android asks the user to
 * allow the change; when the user declines, nothing at all is changed. The tag write is best
 * effort: the original bytes are kept in the cache while it runs and put back if anything fails,
 * so a file is never left half written.
 */
object SongFileEditor {

    enum class Status {
        /** The request finished; check [Outcome.renamed] and [Outcome.tagsWritten]. */
        DONE,

        /** The system has to ask the user first; retry the same call after [Outcome.permission]. */
        NEEDS_PERMISSION,

        /** The song has no file behind it (nothing on the device to change). */
        NO_FILE,

        /** The file could not be renamed, so nothing was changed. */
        FAILED
    }

    data class Outcome(
        val status: Status,
        val renamed: Boolean = false,
        val tagsWritten: Boolean = false,
        val displayName: String? = null,
        val contentUri: String? = null,
        val filePath: String? = null,
        val songId: String? = null,
        val permission: IntentSender? = null
    )

    private data class FileInfo(
        val displayName: String,
        val size: Long,
        val mediaId: Long,
        val path: String?
    )

    /**
     * Applies [newTitle], [newArtist], [coverFile] and the name [renameBase] to the file of [song].
     * A null field is left as it is. [renameBase] is the wanted name without its extension.
     */
    fun edit(
        context: Context,
        song: Song,
        newTitle: String? = null,
        newArtist: String? = null,
        coverFile: File? = null,
        renameBase: String? = null
    ): Outcome {
        val uriString = song.contentUri
        if (uriString.isNullOrBlank()) return Outcome(Status.NO_FILE)
        val uri = try {
            Uri.parse(uriString)
        } catch (_: Exception) {
            return Outcome(Status.NO_FILE)
        }
        val info = queryInfo(context, uri) ?: return Outcome(Status.NO_FILE)

        val extension = info.displayName.substringAfterLast('.', "")
        val currentBase = if (extension.isEmpty()) {
            info.displayName
        } else {
            info.displayName.dropLast(extension.length + 1)
        }
        val wantedBase = sanitizeBaseName(renameBase ?: "")
        val wantRename = wantedBase.isNotEmpty() && wantedBase != currentBase
        val targetName = if (wantRename) {
            if (extension.isEmpty()) wantedBase else "$wantedBase.$extension"
        } else {
            info.displayName
        }

        val isMp3 = extension.equals("mp3", ignoreCase = true)
        val picture = coverFile?.let { preparePicture(it) }
        val wantTags = isMp3 && (newTitle != null || newArtist != null || picture != null)

        if (!wantRename && !wantTags) {
            return Outcome(
                status = Status.DONE,
                displayName = info.displayName,
                contentUri = uri.toString(),
                filePath = info.path,
                songId = song.id
            )
        }

        // 1. Rename first: it is the step that needs the system's permission, and it leaves the
        //    file untouched when the user says no.
        if (wantRename) {
            val blocked = rename(context, uri, targetName)
            if (blocked != null) return blocked
        }

        // 2. Write the tags, with a copy of the original bytes kept in the cache to undo a failure.
        var tagsWritten = false
        if (wantTags) {
            val workDir = File(context.cacheDir, "song_edits").apply { mkdirs() }
            val stamp = System.currentTimeMillis()
            val backup = File(workDir, "backup_$stamp.tmp")
            val prepared = File(workDir, "prepared_$stamp.tmp")
            try {
                if (copyUriToFile(context, uri, backup)) {
                    val built = try {
                        buildTaggedFile(backup, prepared, newTitle, newArtist, picture)
                    } catch (_: Exception) {
                        false
                    }
                    if (built && canReadFile(prepared)) {
                        if (writeFileToUri(context, uri, prepared) && canRead(context, uri)) {
                            tagsWritten = true
                        } else {
                            // Put the original bytes back: a half written file is worse than an
                            // unchanged one.
                            writeFileToUri(context, uri, backup)
                        }
                    }
                }
            } finally {
                backup.delete()
                prepared.delete()
            }
        }

        val after = queryInfo(context, uri)
        return Outcome(
            status = Status.DONE,
            renamed = wantRename,
            tagsWritten = tagsWritten,
            displayName = after?.displayName ?: targetName,
            contentUri = uri.toString(),
            filePath = after?.path ?: info.path,
            songId = after?.let { "device_${it.mediaId}" } ?: song.id
        )
    }

    /** Removes characters a file name cannot hold, and keeps it a sensible length. */
    fun sanitizeBaseName(raw: String): String {
        var name = raw.trim().replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), " ")
        name = name.replace(Regex("\\s+"), " ").trim().trimEnd('.', ' ')
        if (name.length > 80) name = name.take(80).trim().trimEnd('.', ' ')
        return name
    }

    /**
     * Renames the file behind [uri]. Returns null on success, or the outcome to report when the
     * rename did not happen.
     */
    private fun rename(context: Context, uri: Uri, newName: String): Outcome? {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, newName)
        }
        return try {
            val updated = resolver.update(uri, values, null, null)
            if (updated > 0) null else Outcome(Status.FAILED)
        } catch (e: SecurityException) {
            // The file belongs to another app (a download, a received track): Android needs the
            // user's go-ahead before it can be renamed.
            val sender = when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> try {
                    MediaStore.createWriteRequest(resolver, listOf(uri)).intentSender
                } catch (_: Exception) {
                    null
                }
                Build.VERSION.SDK_INT == Build.VERSION_CODES.Q -> {
                    val recoverable = e as? android.app.RecoverableSecurityException
                    recoverable?.userAction?.actionIntent?.intentSender
                }
                else -> null
            }
            if (sender == null) Outcome(Status.FAILED) else Outcome(Status.NEEDS_PERMISSION, permission = sender)
        } catch (e: Exception) {
            Outcome(Status.FAILED)
        }
    }

    private fun queryInfo(context: Context, uri: Uri): FileInfo? {
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATA
        )
        return try {
            context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return null
                val id = cursor.getLong(0)
                val path = if (cursor.isNull(3)) null else cursor.getString(3)
                val name = cursor.getString(1) ?: path?.substringAfterLast('/') ?: return null
                val size = cursor.getLong(2)
                FileInfo(displayName = name, size = size, mediaId = id, path = path)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun copyUriToFile(context: Context, uri: Uri, target: File): Boolean {
        return try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                target.outputStream().use { output -> input.copyTo(output, 64 * 1024) }
            } != null
        } catch (_: Exception) {
            false
        }
    }

    private fun buildTaggedFile(
        source: File,
        target: File,
        title: String?,
        artist: String?,
        picture: Pair<ByteArray, String>?
    ): Boolean {
        return try {
            val ok = source.inputStream().use { input ->
                target.outputStream().use { output ->
                    Id3Tags.rewrite(input, output, title, artist, picture?.first, picture?.second)
                }
            }
            ok && target.length() > 0
        } catch (_: Exception) {
            false
        }
    }

    private fun writeFileToUri(context: Context, uri: Uri, source: File): Boolean {
        return try {
            val output = context.contentResolver.openOutputStream(uri, "wt") ?: return false
            output.use { out -> source.inputStream().use { it.copyTo(out, 64 * 1024) } }
            updateSize(context, uri, source.length())
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun updateSize(context: Context, uri: Uri, size: Long) {
        try {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.SIZE, size)
                put(MediaStore.MediaColumns.DATE_MODIFIED, System.currentTimeMillis() / 1000)
            }
            context.contentResolver.update(uri, values, null, null)
        } catch (_: Exception) {
        }
    }

    /** True when the file still opens as playable audio after a change. */
    private fun canReadFile(file: File): Boolean {
        return try {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(file.absolutePath)
                !retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION).isNullOrBlank()
            } finally {
                retriever.release()
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun canRead(context: Context, uri: Uri): Boolean {
        return try {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, uri)
                !retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION).isNullOrBlank()
            } finally {
                retriever.release()
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Turns the picked cover into a JPEG small enough to sit inside an audio file: a full size
     * phone photo would add megabytes to every song.
     */
    private fun preparePicture(file: File): Pair<ByteArray, String>? {
        val bytes = try {
            file.readBytes()
        } catch (_: Exception) {
            null
        } ?: return null
        if (bytes.isEmpty()) return null

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val longest = max(bounds.outWidth, bounds.outHeight)
        if (longest <= 0) return null

        var sample = 1
        while (longest / sample > 1200) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        } catch (_: Exception) {
            null
        } ?: return null

        val scaled = if (max(decoded.width, decoded.height) > 1000) {
            val ratio = 1000f / max(decoded.width, decoded.height)
            Bitmap.createScaledBitmap(
                decoded,
                max(1, (decoded.width * ratio).toInt()),
                max(1, (decoded.height * ratio).toInt()),
                true
            )
        } else {
            decoded
        }
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 90, out)
        if (scaled !== decoded && !scaled.isRecycled) scaled.recycle()
        if (!decoded.isRecycled) decoded.recycle()
        val jpeg = out.toByteArray()
        return if (jpeg.isEmpty()) null else Pair(jpeg, "image/jpeg")
    }
}
