package com.example.data

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream

/**
 * Reads and rewrites the ID3v2 tag at the start of an MP3 file.
 *
 * Only the fields this app edits (title, artist, cover) are replaced. Every other frame is copied
 * through untouched, so album, year, track number and lyrics already inside the file stay as they
 * were. Nothing here touches the audio data itself: the audio bytes are copied straight after the
 * new tag.
 */
object Id3Tags {

    private const val HEADER_SIZE = 10

    private class ExistingTag(val version: Int, val frames: List<ByteArray>)

    /**
     * Writes [input] to [output] with its ID3v2 tag replaced by [title], [artist] and [picture].
     * A null field keeps whatever the file already has. Returns false when the file's tag cannot
     * be handled safely (unknown version, unsynchronised tag, damaged tag): the caller must then
     * leave the original file alone.
     */
    fun rewrite(
        input: InputStream,
        output: OutputStream,
        title: String?,
        artist: String?,
        picture: ByteArray?,
        pictureMime: String?
    ): Boolean {
        val head = ByteArray(HEADER_SIZE)
        val headLen = readFully(input, head, 0, HEADER_SIZE)
        val hasTag = headLen == HEADER_SIZE &&
            head[0] == 'I'.code.toByte() &&
            head[1] == 'D'.code.toByte() &&
            head[2] == '3'.code.toByte()

        var version = 3
        var frames: List<ByteArray> = emptyList()

        if (hasTag) {
            val parsed = parseTag(input, head) ?: return false
            version = parsed.version
            frames = parsed.frames
        }

        output.write(buildTag(version, frames, title, artist, picture, pictureMime))
        if (!hasTag) output.write(head, 0, headLen)
        copyRest(input, output)
        return true
    }

    /** Length in bytes of the ID3v2 tag at the start of [input], 0 when there is none. */
    fun tagLength(input: InputStream): Long {
        val head = ByteArray(HEADER_SIZE)
        val headLen = readFully(input, head, 0, HEADER_SIZE)
        if (headLen != HEADER_SIZE) return 0L
        if (head[0] != 'I'.code.toByte() || head[1] != 'D'.code.toByte() || head[2] != '3'.code.toByte()) return 0L
        val flags = head[5].toInt() and 0xFF
        val size = syncSafe(head, 6)
        val footer = if (flags and 0x10 != 0) 10 else 0
        return (HEADER_SIZE + size + footer).toLong()
    }

    private fun parseTag(input: InputStream, head: ByteArray): ExistingTag? {
        val version = head[3].toInt() and 0xFF
        if (version != 3 && version != 4) return null
        val flags = head[5].toInt() and 0xFF
        // An unsynchronised tag stores its bytes differently; rewriting it without undoing that
        // would corrupt the frames, so it is left alone.
        if (flags and 0x80 != 0) return null

        val size = syncSafe(head, 6)
        if (size <= 0 || size > 32 * 1024 * 1024) return null
        val body = ByteArray(size)
        if (readFully(input, body, 0, size) != size) return null

        if (flags and 0x10 != 0) {
            val footer = ByteArray(HEADER_SIZE)
            readFully(input, footer, 0, HEADER_SIZE)
        }
        return ExistingTag(version, parseFrames(body, version, flags))
    }

    private fun parseFrames(body: ByteArray, version: Int, tagFlags: Int): List<ByteArray> {
        val kept = ArrayList<ByteArray>()
        var pos = 0
        if (tagFlags and 0x40 != 0) {
            pos = if (version == 4) syncSafe(body, 0) else 4 + be32(body, 0)
            if (pos < 0 || pos > body.size) return kept
        }
        while (pos + 10 <= body.size) {
            val id = String(body, pos, 4, Charsets.ISO_8859_1)
            if (id[0] == '\u0000') break
            if (!isFrameId(id)) break
            val frameSize = if (version == 4) syncSafe(body, pos + 4) else be32(body, pos + 4)
            val formatFlags = body[pos + 9].toInt() and 0xFF
            val dataStart = pos + 10
            val end = dataStart + frameSize
            if (frameSize <= 0 || end > body.size) break

            // Frames that need extra decoding (compressed, encrypted, grouped, per-frame
            // unsynchronised) are dropped rather than copied in a form a player cannot read.
            val undecodable = if (version == 4) {
                formatFlags and 0x4D != 0
            } else {
                formatFlags and 0xE0 != 0
            }
            if (!undecodable) {
                kept.add(body.copyOfRange(pos, end))
            }
            pos = end
        }
        return kept
    }

    private fun buildTag(
        version: Int,
        frames: List<ByteArray>,
        title: String?,
        artist: String?,
        picture: ByteArray?,
        pictureMime: String?
    ): ByteArray {
        val body = ByteArrayOutputStream()
        for (frame in frames) {
            val id = String(frame, 0, 4, Charsets.ISO_8859_1)
            if (id == "TIT2" && title != null) continue
            if (id == "TPE1" && artist != null) continue
            if (id == "APIC" && picture != null) continue
            body.write(frame)
        }
        if (title != null) body.write(textFrame("TIT2", version, title))
        if (artist != null) body.write(textFrame("TPE1", version, artist))
        if (picture != null && picture.isNotEmpty()) {
            body.write(pictureFrame(version, picture, pictureMime ?: "image/jpeg"))
        }

        val bodyBytes = body.toByteArray()
        val header = ByteArray(HEADER_SIZE)
        header[0] = 'I'.code.toByte()
        header[1] = 'D'.code.toByte()
        header[2] = '3'.code.toByte()
        header[3] = version.toByte()
        header[4] = 0
        header[5] = 0
        writeSyncSafe(header, 6, bodyBytes.size)

        val out = ByteArrayOutputStream(HEADER_SIZE + bodyBytes.size)
        out.write(header)
        out.write(bodyBytes)
        return out.toByteArray()
    }

    private fun textFrame(id: String, version: Int, text: String): ByteArray {
        val data = if (version == 4) {
            // ID3v2.4 understands UTF-8 directly.
            byteArrayOf(0x03) + text.toByteArray(Charsets.UTF_8)
        } else {
            // ID3v2.3 has no UTF-8 encoding, so the text is written as UTF-16 with a byte order mark.
            byteArrayOf(0x01, 0xFF.toByte(), 0xFE.toByte()) + text.toByteArray(Charsets.UTF_16LE)
        }
        return frame(id, data, version)
    }

    private fun pictureFrame(version: Int, picture: ByteArray, mime: String): ByteArray {
        val data = ByteArrayOutputStream()
        data.write(0x00)                                   // text encoding for the description
        data.write(mime.toByteArray(Charsets.ISO_8859_1))
        data.write(0x00)
        data.write(0x03)                                   // picture type: front cover
        data.write(0x00)                                   // empty description
        data.write(picture)
        return frame("APIC", data.toByteArray(), version)
    }

    private fun frame(id: String, data: ByteArray, version: Int): ByteArray {
        val out = ByteArrayOutputStream(10 + data.size)
        out.write(id.toByteArray(Charsets.ISO_8859_1))
        // A v2.4 frame stores its size as a syncsafe integer, a v2.3 frame as a plain 32-bit one.
        val sizeBytes = ByteArray(4)
        if (version == 4) {
            writeSyncSafe(sizeBytes, 0, data.size)
        } else {
            sizeBytes[0] = ((data.size ushr 24) and 0xFF).toByte()
            sizeBytes[1] = ((data.size ushr 16) and 0xFF).toByte()
            sizeBytes[2] = ((data.size ushr 8) and 0xFF).toByte()
            sizeBytes[3] = (data.size and 0xFF).toByte()
        }
        out.write(sizeBytes)
        out.write(0x00)
        out.write(0x00)
        out.write(data)
        return out.toByteArray()
    }

    private fun isFrameId(id: String): Boolean =
        id.length == 4 && id.all { (it in 'A'..'Z') || (it in '0'..'9') }

    private fun syncSafe(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0x7F) shl 21) or
            ((bytes[offset + 1].toInt() and 0x7F) shl 14) or
            ((bytes[offset + 2].toInt() and 0x7F) shl 7) or
            (bytes[offset + 3].toInt() and 0x7F)

    private fun writeSyncSafe(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = ((value ushr 21) and 0x7F).toByte()
        bytes[offset + 1] = ((value ushr 14) and 0x7F).toByte()
        bytes[offset + 2] = ((value ushr 7) and 0x7F).toByte()
        bytes[offset + 3] = (value and 0x7F).toByte()
    }

    private fun be32(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)

    private fun readFully(input: InputStream, buffer: ByteArray, offset: Int, length: Int): Int {
        var read = 0
        while (read < length) {
            val n = input.read(buffer, offset + read, length - read)
            if (n <= 0) break
            read += n
        }
        return read
    }

    private fun copyRest(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n <= 0) break
            output.write(buffer, 0, n)
        }
    }
}
