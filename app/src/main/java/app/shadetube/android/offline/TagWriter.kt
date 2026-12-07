package app.shadetube.android.offline

import android.content.Context
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.min

data class AudioTagData(
    val title: String? = null,
    val artist: String? = null,
    val albumArtist: String? = null,
    val album: String? = null,
    val genre: String? = null,
    val year: String? = null,
    val trackNumber: Int? = null,
    val discNumber: Int? = null,
    val comment: String? = null,
    val bpm: Int? = null,
    val initialKey: String? = null,
    val lyrics: String? = null,
    val coverJpeg: ByteArray? = null,
) {
    fun mergeOver(existing: AudioTagData): AudioTagData = AudioTagData(
        title = title?.takeIf { it.isNotEmpty() } ?: existing.title,
        artist = artist?.takeIf { it.isNotEmpty() } ?: existing.artist,
        albumArtist = albumArtist?.takeIf { it.isNotEmpty() } ?: existing.albumArtist,
        album = album?.takeIf { it.isNotEmpty() } ?: existing.album,
        genre = genre?.takeIf { it.isNotEmpty() } ?: existing.genre,
        year = year?.takeIf { it.isNotEmpty() } ?: existing.year,
        trackNumber = trackNumber ?: existing.trackNumber,
        discNumber = discNumber ?: existing.discNumber,
        comment = comment?.takeIf { it.isNotEmpty() } ?: existing.comment,
        bpm = bpm ?: existing.bpm,
        initialKey = initialKey?.takeIf { it.isNotEmpty() } ?: existing.initialKey,
        lyrics = lyrics?.takeIf { it.isNotEmpty() } ?: existing.lyrics,
        coverJpeg = coverJpeg ?: existing.coverJpeg,
    )
}

enum class TagContainer { MP3, FLAC, MP4, UNKNOWN }

/**
 * Pure-Kotlin binary audio tag reader & writer supporting:
 * - MP3 (ID3v2.3 / ID3v2.4 frames: TIT2, TPE1, TPE2, TALB, TCON, TDRC, TRCK, TPOS, COMM, TBPM, TKEY, USLT, APIC)
 * - FLAC (VORBIS_COMMENT + METADATA_BLOCK_PICTURE)
 * - MP4 / M4A (moov -> udta -> meta -> ilst: ©nam, ©ART, aART, ©alb, ©gen, ©day, trkn, disk, ©cmt, tmpo, ©lyr, covr, ----:initialkey)
 * Every file write computes a SHA-256 hash of the raw audio payload before and after writing to guarantee zero audio corruption.
 */
object TagWriter {

    fun detectContainer(bytes: ByteArray, fileNameHint: String = ""): TagContainer {
        if (bytes.size >= 4) {
            if (bytes[0] == 'f'.code.toByte() && bytes[1] == 'L'.code.toByte() &&
                bytes[2] == 'a'.code.toByte() && bytes[3] == 'C'.code.toByte()
            ) return TagContainer.FLAC
            if (bytes.size >= 8 && bytes[4] == 'f'.code.toByte() && bytes[5] == 't'.code.toByte() &&
                bytes[6] == 'y'.code.toByte() && bytes[7] == 'p'.code.toByte()
            ) return TagContainer.MP4
            if (bytes[0] == 'I'.code.toByte() && bytes[1] == 'D'.code.toByte() &&
                bytes[2] == '3'.code.toByte()
            ) return TagContainer.MP3
            if ((bytes[0].toInt() and 0xFF) == 0xFF && (bytes[1].toInt() and 0xE0) == 0xE0) {
                return TagContainer.MP3
            }
        }
        val ext = fileNameHint.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT)
        return when (ext) {
            "mp3" -> TagContainer.MP3
            "flac" -> TagContainer.FLAC
            "m4a", "mp4", "m4b", "alac" -> TagContainer.MP4
            else -> TagContainer.UNKNOWN
        }
    }

    fun readTags(file: File): AudioTagData {
        if (!file.exists() || !file.isFile) return AudioTagData()
        val bytes = runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val maxRead = min(file.length(), 4L * 1024L * 1024L).toInt()
                ByteArray(maxRead).also { raf.readFully(it) }
            }
        }.getOrNull() ?: return AudioTagData()
        return readTagsFromBytes(bytes, file.name)
    }

    fun readTagsFromBytes(bytes: ByteArray, fileNameHint: String = ""): AudioTagData {
        return when (detectContainer(bytes, fileNameHint)) {
            TagContainer.MP3 -> readId3v2(bytes)
            TagContainer.FLAC -> readFlac(bytes)
            TagContainer.MP4 -> readMp4(bytes)
            TagContainer.UNKNOWN -> AudioTagData()
        }
    }

    /**
     * Atomically writes updated tags to [file] while verifying that the audio payload SHA-256 is bit-identical.
     */
    fun writeTags(file: File, updates: AudioTagData, mergeWithExisting: Boolean = true): Result<Unit> = runCatching {
        require(file.exists() && file.isFile) { "File does not exist: ${file.absolutePath}" }
        val original = file.readBytes()
        val updated = rewriteBytes(original, updates, file.name, mergeWithExisting)
        val tmp = File(file.parentFile, "${file.name}.tagtmp")
        tmp.writeBytes(updated)
        if (!tmp.renameTo(file)) {
            file.writeBytes(updated)
            tmp.delete()
        }
    }

    fun writeTagsToSafUri(context: Context, uri: Uri, displayName: String, updates: AudioTagData, mergeWithExisting: Boolean = true): Result<Unit> = runCatching {
        val original = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: error("Unable to open SAF file for reading")
        val updated = rewriteBytes(original, updates, displayName, mergeWithExisting)
        context.contentResolver.openOutputStream(uri, "wt")?.use { out ->
            out.write(updated)
            out.flush()
        } ?: error("Unable to open SAF file for writing")
    }

    fun rewriteBytes(
        original: ByteArray,
        updates: AudioTagData,
        fileNameHint: String = "",
        mergeWithExisting: Boolean = true,
    ): ByteArray {
        val container = detectContainer(original, fileNameHint)
        require(container != TagContainer.UNKNOWN) { "Unsupported tag container: $fileNameHint" }
        val existing = if (mergeWithExisting) readTagsFromBytes(original, fileNameHint) else AudioTagData()
        val finalTags = updates.mergeOver(existing)

        val beforeAudioHash = audioPayloadSha256(original, container)
        val rewritten = when (container) {
            TagContainer.MP3 -> writeId3v2(original, finalTags)
            TagContainer.FLAC -> writeFlac(original, finalTags)
            TagContainer.MP4 -> writeMp4(original, finalTags)
            TagContainer.UNKNOWN -> original
        }
        val afterAudioHash = audioPayloadSha256(rewritten, container)
        check(beforeAudioHash == afterAudioHash) {
            "Audio payload integrity verification failed ($beforeAudioHash != $afterAudioHash)"
        }
        return rewritten
    }

    fun audioPayloadSha256(bytes: ByteArray, container: TagContainer): String {
        val md = MessageDigest.getInstance("SHA-256")
        when (container) {
            TagContainer.MP3 -> {
                val start = id3v2ByteLength(bytes)
                val end = if (bytes.size >= start + 128 &&
                    bytes[bytes.size - 128] == 'T'.code.toByte() &&
                    bytes[bytes.size - 127] == 'A'.code.toByte() &&
                    bytes[bytes.size - 126] == 'G'.code.toByte()
                ) bytes.size - 128 else bytes.size
                if (end > start) md.update(bytes, start, end - start)
            }
            TagContainer.FLAC -> {
                val audioStart = flacAudioOffset(bytes)
                if (audioStart in 4..bytes.size) md.update(bytes, audioStart, bytes.size - audioStart)
            }
            TagContainer.MP4 -> {
                val atoms = parseTopLevelMp4Atoms(bytes)
                for (a in atoms) {
                    if (a.type == "mdat" && a.dataOffset < a.endOffset) {
                        md.update(bytes, a.dataOffset, a.endOffset - a.dataOffset)
                    }
                }
            }
            TagContainer.UNKNOWN -> md.update(bytes)
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    // ==================== MP3 / ID3v2.4 ====================

    private fun id3v2ByteLength(bytes: ByteArray): Int {
        if (bytes.size < 10 || bytes[0] != 'I'.code.toByte() || bytes[1] != 'D'.code.toByte() || bytes[2] != '3'.code.toByte()) {
            return 0
        }
        val flags = bytes[5].toInt() and 0xFF
        val size = decodeSyncSafe(bytes, 6)
        val footer = if ((flags and 0x10) != 0) 10 else 0
        return min(bytes.size, 10 + size + footer)
    }

    private fun readId3v2(bytes: ByteArray): AudioTagData {
        val tagEnd = id3v2ByteLength(bytes)
        if (tagEnd <= 10) return AudioTagData()
        val ver = bytes[3].toInt() and 0xFF
        var pos = 10
        var title: String? = null
        var artist: String? = null
        var albumArtist: String? = null
        var album: String? = null
        var genre: String? = null
        var year: String? = null
        var trackNum: Int? = null
        var discNum: Int? = null
        var comment: String? = null
        var bpm: Int? = null
        var initialKey: String? = null
        var lyrics: String? = null
        var cover: ByteArray? = null

        while (pos + 10 <= tagEnd) {
            val id = String(bytes, pos, 4, Charsets.ISO_8859_1)
            if (id.all { it == '\u0000' }) break
            val frameSize = if (ver >= 4) decodeSyncSafe(bytes, pos + 4)
            else ByteBuffer.wrap(bytes, pos + 4, 4).order(ByteOrder.BIG_ENDIAN).int
            if (frameSize <= 0 || pos + 10 + frameSize > tagEnd) break
            val dataOff = pos + 10

            when (id) {
                "TIT2" -> title = decodeId3TextFrame(bytes, dataOff, frameSize)
                "TPE1" -> artist = decodeId3TextFrame(bytes, dataOff, frameSize)
                "TPE2" -> albumArtist = decodeId3TextFrame(bytes, dataOff, frameSize)
                "TALB" -> album = decodeId3TextFrame(bytes, dataOff, frameSize)
                "TCON" -> genre = decodeId3TextFrame(bytes, dataOff, frameSize)
                "TDRC", "TYER" -> if (year == null) year = decodeId3TextFrame(bytes, dataOff, frameSize)?.take(4)
                "TRCK" -> trackNum = decodeId3TextFrame(bytes, dataOff, frameSize)?.substringBefore('/')?.toIntOrNull()
                "TPOS" -> discNum = decodeId3TextFrame(bytes, dataOff, frameSize)?.substringBefore('/')?.toIntOrNull()
                "TBPM" -> bpm = decodeId3TextFrame(bytes, dataOff, frameSize)?.toDoubleOrNull()?.toInt()
                "TKEY" -> initialKey = decodeId3TextFrame(bytes, dataOff, frameSize)
                "COMM" -> comment = decodeId3LangTextFrame(bytes, dataOff, frameSize)
                "USLT" -> lyrics = decodeId3LangTextFrame(bytes, dataOff, frameSize)
                "APIC" -> if (cover == null) cover = extractApicImage(bytes, dataOff, frameSize)
            }
            pos += 10 + frameSize
        }
        return AudioTagData(
            title = title,
            artist = artist,
            albumArtist = albumArtist,
            album = album,
            genre = genre,
            year = year,
            trackNumber = trackNum,
            discNumber = discNum,
            comment = comment,
            bpm = bpm,
            initialKey = initialKey,
            lyrics = lyrics,
            coverJpeg = cover,
        )
    }

    private fun writeId3v2(original: ByteArray, tags: AudioTagData): ByteArray {
        val frames = ByteArrayOutputStream()
        fun addText(id: String, value: String?) {
            val v = value?.trim().orEmpty()
            if (v.isEmpty()) return
            val payload = byteArrayOf(3) + v.toByteArray(Charsets.UTF_8)
            writeId3v24Frame(frames, id, payload)
        }
        addText("TIT2", tags.title)
        addText("TPE1", tags.artist)
        addText("TPE2", tags.albumArtist)
        addText("TALB", tags.album)
        addText("TCON", tags.genre)
        addText("TDRC", tags.year)
        tags.trackNumber?.takeIf { it > 0 }?.let { addText("TRCK", it.toString()) }
        tags.discNumber?.takeIf { it > 0 }?.let { addText("TPOS", it.toString()) }
        tags.bpm?.takeIf { it > 0 }?.let { addText("TBPM", it.toString()) }
        addText("TKEY", tags.initialKey)
        tags.comment?.takeIf { it.isNotBlank() }?.let { c ->
            val p = byteArrayOf(3, 'e'.code.toByte(), 'n'.code.toByte(), 'g'.code.toByte(), 0) + c.toByteArray(Charsets.UTF_8)
            writeId3v24Frame(frames, "COMM", p)
        }
        tags.lyrics?.takeIf { it.isNotBlank() }?.let { l ->
            val p = byteArrayOf(3, 'e'.code.toByte(), 'n'.code.toByte(), 'g'.code.toByte(), 0) + l.toByteArray(Charsets.UTF_8)
            writeId3v24Frame(frames, "USLT", p)
        }
        tags.coverJpeg?.takeIf { it.isNotEmpty() }?.let { img ->
            val mime = if (img.size >= 4 && img[0] == 0x89.toByte() && img[1] == 'P'.code.toByte()) "image/png" else "image/jpeg"
            val p = ByteArrayOutputStream()
            p.write(3) // UTF-8
            p.write(mime.toByteArray(Charsets.ISO_8859_1))
            p.write(0)
            p.write(3) // Front cover
            p.write(0) // empty description
            p.write(img)
            writeId3v24Frame(frames, "APIC", p.toByteArray())
        }

        val frameBytes = frames.toByteArray()
        val audioStart = id3v2ByteLength(original)
        val out = ByteArrayOutputStream(10 + frameBytes.size + (original.size - audioStart))
        out.write("ID3".toByteArray(Charsets.ISO_8859_1))
        out.write(4) // v2.4
        out.write(0)
        out.write(0) // flags
        out.write(encodeSyncSafe(frameBytes.size))
        out.write(frameBytes)
        out.write(original, audioStart, original.size - audioStart)
        return out.toByteArray()
    }

    private fun writeId3v24Frame(out: ByteArrayOutputStream, id: String, payload: ByteArray) {
        out.write(id.toByteArray(Charsets.ISO_8859_1))
        out.write(encodeSyncSafe(payload.size))
        out.write(0)
        out.write(0)
        out.write(payload)
    }

    private fun decodeId3TextFrame(bytes: ByteArray, offset: Int, len: Int): String? {
        if (len <= 1) return null
        val enc = bytes[offset].toInt() and 0xFF
        val s = decodeId3String(bytes, offset + 1, len - 1, enc)
        return s.trimEnd('\u0000').trim().ifEmpty { null }
    }

    private fun decodeId3LangTextFrame(bytes: ByteArray, offset: Int, len: Int): String? {
        if (len <= 5) return null
        val enc = bytes[offset].toInt() and 0xFF
        val body = decodeId3String(bytes, offset + 4, len - 4, enc)
        val nul = body.indexOf('\u0000')
        val value = if (nul >= 0) body.substring(nul + 1) else body
        return value.trimEnd('\u0000').trim().ifEmpty { null }
    }

    private fun decodeId3String(bytes: ByteArray, offset: Int, len: Int, enc: Int): String {
        if (len <= 0) return ""
        return when (enc) {
            1 -> String(bytes, offset, len, Charsets.UTF_16)
            2 -> String(bytes, offset, len, Charsets.UTF_16BE)
            3 -> String(bytes, offset, len, Charsets.UTF_8)
            else -> String(bytes, offset, len, Charsets.ISO_8859_1)
        }
    }

    private fun extractApicImage(bytes: ByteArray, offset: Int, len: Int): ByteArray? {
        if (len < 6) return null
        val enc = bytes[offset].toInt() and 0xFF
        var p = offset + 1
        val end = offset + len
        while (p < end && bytes[p] != 0.toByte()) p++
        p++ // skip NUL after mime
        if (p >= end) return null
        p++ // skip picture type
        if (enc == 1 || enc == 2) {
            while (p + 1 < end && !(bytes[p] == 0.toByte() && bytes[p + 1] == 0.toByte())) p += 2
            p += 2
        } else {
            while (p < end && bytes[p] != 0.toByte()) p++
            p++
        }
        if (p >= end) return null
        return bytes.copyOfRange(p, end)
    }

    private fun decodeSyncSafe(bytes: ByteArray, off: Int): Int =
        ((bytes[off].toInt() and 0x7F) shl 21) or
            ((bytes[off + 1].toInt() and 0x7F) shl 14) or
            ((bytes[off + 2].toInt() and 0x7F) shl 7) or
            (bytes[off + 3].toInt() and 0x7F)

    private fun encodeSyncSafe(value: Int): ByteArray = byteArrayOf(
        ((value ushr 21) and 0x7F).toByte(),
        ((value ushr 14) and 0x7F).toByte(),
        ((value ushr 7) and 0x7F).toByte(),
        (value and 0x7F).toByte(),
    )

    // ==================== FLAC (VORBIS_COMMENT + PICTURE) ====================

    private fun flacAudioOffset(bytes: ByteArray): Int {
        if (bytes.size < 8) return bytes.size
        var pos = 4
        while (pos + 4 <= bytes.size) {
            val h = bytes[pos].toInt() and 0xFF
            val isLast = (h and 0x80) != 0
            val len = ((bytes[pos + 1].toInt() and 0xFF) shl 16) or
                ((bytes[pos + 2].toInt() and 0xFF) shl 8) or
                (bytes[pos + 3].toInt() and 0xFF)
            pos += 4 + len
            if (isLast) return min(pos, bytes.size)
        }
        return bytes.size
    }

    private fun readFlac(bytes: ByteArray): AudioTagData {
        var pos = 4
        val comments = mutableMapOf<String, String>()
        var cover: ByteArray? = null
        while (pos + 4 <= bytes.size) {
            val h = bytes[pos].toInt() and 0xFF
            val isLast = (h and 0x80) != 0
            val type = h and 0x7F
            val len = ((bytes[pos + 1].toInt() and 0xFF) shl 16) or
                ((bytes[pos + 2].toInt() and 0xFF) shl 8) or
                (bytes[pos + 3].toInt() and 0xFF)
            pos += 4
            if (pos + len > bytes.size) break
            if (type == 4) {
                val bb = ByteBuffer.wrap(bytes, pos, len).order(ByteOrder.LITTLE_ENDIAN)
                if (bb.remaining() >= 4) {
                    val vLen = bb.int
                    if (vLen >= 0 && bb.remaining() >= vLen + 4) {
                        bb.position(bb.position() + vLen)
                        val count = bb.int
                        for (i in 0 until count.coerceAtMost(512)) {
                            if (bb.remaining() < 4) break
                            val cLen = bb.int
                            if (cLen < 0 || bb.remaining() < cLen) break
                            val arr = ByteArray(cLen)
                            bb.get(arr)
                            val s = String(arr, Charsets.UTF_8)
                            val eq = s.indexOf('=')
                            if (eq > 0) {
                                comments.putIfAbsent(s.substring(0, eq).uppercase(java.util.Locale.ROOT), s.substring(eq + 1))
                            }
                        }
                    }
                }
            } else if (type == 6 && cover == null) {
                val bb = ByteBuffer.wrap(bytes, pos, len).order(ByteOrder.BIG_ENDIAN)
                if (bb.remaining() >= 32) {
                    bb.int // picture type
                    val mLen = bb.int
                    if (mLen in 0..bb.remaining()) bb.position(bb.position() + mLen)
                    val dLen = if (bb.remaining() >= 4) bb.int else -1
                    if (dLen in 0..bb.remaining()) bb.position(bb.position() + dLen)
                    if (bb.remaining() >= 20) {
                        bb.position(bb.position() + 16) // w, h, depth, colors
                        val imgLen = bb.int
                        if (imgLen in 1..bb.remaining()) {
                            cover = ByteArray(imgLen).also { bb.get(it) }
                        }
                    }
                }
            }
            pos += len
            if (isLast) break
        }
        return AudioTagData(
            title = comments["TITLE"],
            artist = comments["ARTIST"],
            albumArtist = comments["ALBUMARTIST"],
            album = comments["ALBUM"],
            genre = comments["GENRE"],
            year = comments["DATE"]?.take(4) ?: comments["YEAR"]?.take(4),
            trackNumber = comments["TRACKNUMBER"]?.substringBefore('/')?.toIntOrNull(),
            discNumber = comments["DISCNUMBER"]?.substringBefore('/')?.toIntOrNull(),
            comment = comments["COMMENT"],
            bpm = comments["BPM"]?.toDoubleOrNull()?.toInt(),
            initialKey = comments["INITIALKEY"],
            lyrics = comments["LYRICS"] ?: comments["UNSYNCEDLYRICS"],
            coverJpeg = cover,
        )
    }

    private fun writeFlac(original: ByteArray, tags: AudioTagData): ByteArray {
        data class Block(val type: Int, val data: ByteArray)
        val preserved = mutableListOf<Block>()
        var pos = 4
        while (pos + 4 <= original.size) {
            val h = original[pos].toInt() and 0xFF
            val isLast = (h and 0x80) != 0
            val type = h and 0x7F
            val len = ((original[pos + 1].toInt() and 0xFF) shl 16) or
                ((original[pos + 2].toInt() and 0xFF) shl 8) or
                (original[pos + 3].toInt() and 0xFF)
            pos += 4
            if (pos + len > original.size) break
            // Preserve STREAMINFO (0), SEEKTABLE (3), CUESHEET (5), APPLICATION (2); replace VORBIS_COMMENT (4) & PICTURE (6)
            if (type != 4 && type != 6 && type != 1) {
                preserved.add(Block(type, original.copyOfRange(pos, pos + len)))
            }
            pos += len
            if (isLast) break
        }
        val audioStart = pos

        // Build VORBIS_COMMENT block
        val entries = mutableListOf<String>()
        fun put(k: String, v: String?) {
            val clean = v?.trim().orEmpty()
            if (clean.isNotEmpty()) entries.add("$k=$clean")
        }
        put("TITLE", tags.title)
        put("ARTIST", tags.artist)
        put("ALBUMARTIST", tags.albumArtist)
        put("ALBUM", tags.album)
        put("GENRE", tags.genre)
        put("DATE", tags.year)
        tags.trackNumber?.takeIf { it > 0 }?.let { put("TRACKNUMBER", it.toString()) }
        tags.discNumber?.takeIf { it > 0 }?.let { put("DISCNUMBER", it.toString()) }
        put("COMMENT", tags.comment)
        tags.bpm?.takeIf { it > 0 }?.let { put("BPM", it.toString()) }
        put("INITIALKEY", tags.initialKey)
        put("LYRICS", tags.lyrics)

        val vcOut = ByteArrayOutputStream()
        val vendor = "ShadeTube".toByteArray(Charsets.UTF_8)
        vcOut.write(leInt(vendor.size))
        vcOut.write(vendor)
        vcOut.write(leInt(entries.size))
        for (e in entries) {
            val b = e.toByteArray(Charsets.UTF_8)
            vcOut.write(leInt(b.size))
            vcOut.write(b)
        }
        preserved.add(Block(4, vcOut.toByteArray()))

        tags.coverJpeg?.takeIf { it.isNotEmpty() }?.let { img ->
            val mime = if (img.size >= 4 && img[0] == 0x89.toByte() && img[1] == 'P'.code.toByte()) "image/png" else "image/jpeg"
            val mimeBytes = mime.toByteArray(Charsets.ISO_8859_1)
            val pOut = ByteArrayOutputStream()
            pOut.write(beInt(3)) // Front cover
            pOut.write(beInt(mimeBytes.size))
            pOut.write(mimeBytes)
            pOut.write(beInt(0)) // desc len
            pOut.write(beInt(0)); pOut.write(beInt(0)); pOut.write(beInt(0)); pOut.write(beInt(0))
            pOut.write(beInt(img.size))
            pOut.write(img)
            preserved.add(Block(6, pOut.toByteArray()))
        }

        val out = ByteArrayOutputStream(original.size + 4096)
        out.write("fLaC".toByteArray(Charsets.ISO_8859_1))
        preserved.forEachIndexed { idx, blk ->
            val lastFlag = if (idx == preserved.lastIndex) 0x80 else 0
            out.write(lastFlag or (blk.type and 0x7F))
            val len = blk.data.size
            out.write((len ushr 16) and 0xFF)
            out.write((len ushr 8) and 0xFF)
            out.write(len and 0xFF)
            out.write(blk.data)
        }
        out.write(original, audioStart, original.size - audioStart)
        return out.toByteArray()
    }

    // ==================== MP4 / M4A (ilst) ====================

    private data class Mp4Atom(
        val type: String,
        val startOffset: Int,
        val dataOffset: Int,
        val endOffset: Int,
    )

    private fun parseTopLevelMp4Atoms(bytes: ByteArray, start: Int = 0, limit: Int = bytes.size): List<Mp4Atom> {
        val list = mutableListOf<Mp4Atom>()
        var pos = start
        while (pos + 8 <= limit) {
            val rawSize = ByteBuffer.wrap(bytes, pos, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL
            val type = String(bytes, pos + 4, 4, Charsets.ISO_8859_1)
            var headerLen = 8
            val size = when (rawSize) {
                0L -> (limit - pos).toLong()
                1L -> {
                    if (pos + 16 > limit) break
                    headerLen = 16
                    ByteBuffer.wrap(bytes, pos + 8, 8).order(ByteOrder.BIG_ENDIAN).long
                }
                else -> rawSize
            }
            if (size < headerLen || pos + size > limit) break
            list.add(Mp4Atom(type, pos, pos + headerLen, (pos + size).toInt()))
            pos += size.toInt()
        }
        return list
    }

    private fun readMp4(bytes: ByteArray): AudioTagData {
        val top = parseTopLevelMp4Atoms(bytes)
        val moov = top.firstOrNull { it.type == "moov" } ?: return AudioTagData()
        val udta = parseTopLevelMp4Atoms(bytes, moov.dataOffset, moov.endOffset).firstOrNull { it.type == "udta" }
            ?: return AudioTagData()
        val meta = parseTopLevelMp4Atoms(bytes, udta.dataOffset, udta.endOffset).firstOrNull { it.type == "meta" }
            ?: return AudioTagData()
        if (meta.dataOffset + 4 > meta.endOffset) return AudioTagData()
        val ilst = parseTopLevelMp4Atoms(bytes, meta.dataOffset + 4, meta.endOffset).firstOrNull { it.type == "ilst" }
            ?: return AudioTagData()

        var title: String? = null
        var artist: String? = null
        var albumArtist: String? = null
        var album: String? = null
        var genre: String? = null
        var year: String? = null
        var trackNum: Int? = null
        var discNum: Int? = null
        var comment: String? = null
        var bpm: Int? = null
        var initialKey: String? = null
        var lyrics: String? = null
        var cover: ByteArray? = null

        for (item in parseTopLevelMp4Atoms(bytes, ilst.dataOffset, ilst.endOffset)) {
            val children = parseTopLevelMp4Atoms(bytes, item.dataOffset, item.endOffset)
            val dataAtom = children.firstOrNull { it.type == "data" } ?: continue
            if (dataAtom.dataOffset + 8 > dataAtom.endOffset) continue
            val payloadOff = dataAtom.dataOffset + 8
            val payloadLen = dataAtom.endOffset - payloadOff
            if (payloadLen <= 0) continue

            fun str(): String = String(bytes, payloadOff, payloadLen, Charsets.UTF_8).trim()
            when (item.type) {
                "\u00A9nam" -> title = str()
                "\u00A9ART" -> artist = str()
                "aART" -> albumArtist = str()
                "\u00A9alb" -> album = str()
                "\u00A9gen" -> genre = str()
                "\u00A9day" -> year = str().take(4)
                "\u00A9cmt" -> comment = str()
                "\u00A9lyr" -> lyrics = str()
                "trkn" -> if (payloadLen >= 4) trackNum = ByteBuffer.wrap(bytes, payloadOff + 2, 2).short.toInt() and 0xFFFF
                "disk" -> if (payloadLen >= 4) discNum = ByteBuffer.wrap(bytes, payloadOff + 2, 2).short.toInt() and 0xFFFF
                "tmpo" -> if (payloadLen >= 2) bpm = ByteBuffer.wrap(bytes, payloadOff, 2).short.toInt() and 0xFFFF
                "covr" -> if (cover == null) cover = bytes.copyOfRange(payloadOff, dataAtom.endOffset)
                "----" -> {
                    val nameAtom = children.firstOrNull { it.type == "name" }
                    if (nameAtom != null && nameAtom.dataOffset + 4 < nameAtom.endOffset) {
                        val keyName = String(bytes, nameAtom.dataOffset + 4, nameAtom.endOffset - nameAtom.dataOffset - 4, Charsets.UTF_8)
                        if (keyName.equals("initialkey", ignoreCase = true)) {
                            initialKey = str()
                        }
                    }
                }
            }
        }
        return AudioTagData(
            title = title,
            artist = artist,
            albumArtist = albumArtist,
            album = album,
            genre = genre,
            year = year,
            trackNumber = trackNum,
            discNumber = discNum,
            comment = comment,
            bpm = bpm,
            initialKey = initialKey,
            lyrics = lyrics,
            coverJpeg = cover,
        )
    }

    private fun writeMp4(original: ByteArray, tags: AudioTagData): ByteArray {
        val topAtoms = parseTopLevelMp4Atoms(original)
        val moovIdx = topAtoms.indexOfFirst { it.type == "moov" }
        val mdatIdx = topAtoms.indexOfFirst { it.type == "mdat" }
        if (moovIdx < 0) return original
        val moov = topAtoms[moovIdx]

        // Build new ilst -> meta -> udta
        val ilstBody = ByteArrayOutputStream()
        fun addTextAtom(fourcc: String, value: String?) {
            val v = value?.trim().orEmpty()
            if (v.isEmpty()) return
            val data = buildMp4DataAtom(1, v.toByteArray(Charsets.UTF_8))
            ilstBody.write(buildMp4Atom(fourcc, data))
        }
        addTextAtom("\u00A9nam", tags.title)
        addTextAtom("\u00A9ART", tags.artist)
        addTextAtom("aART", tags.albumArtist)
        addTextAtom("\u00A9alb", tags.album)
        addTextAtom("\u00A9gen", tags.genre)
        addTextAtom("\u00A9day", tags.year)
        addTextAtom("\u00A9cmt", tags.comment)
        addTextAtom("\u00A9lyr", tags.lyrics)
        tags.trackNumber?.takeIf { it > 0 }?.let { n ->
            val b = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putShort(0).putShort(n.toShort()).putShort(0).putShort(0).array()
            ilstBody.write(buildMp4Atom("trkn", buildMp4DataAtom(0, b)))
        }
        tags.discNumber?.takeIf { it > 0 }?.let { n ->
            val b = ByteBuffer.allocate(6).order(ByteOrder.BIG_ENDIAN).putShort(0).putShort(n.toShort()).putShort(0).array()
            ilstBody.write(buildMp4Atom("disk", buildMp4DataAtom(0, b)))
        }
        tags.bpm?.takeIf { it > 0 }?.let { b ->
            val arr = ByteBuffer.allocate(2).order(ByteOrder.BIG_ENDIAN).putShort(b.toShort()).array()
            ilstBody.write(buildMp4Atom("tmpo", buildMp4DataAtom(21, arr)))
        }
        tags.initialKey?.takeIf { it.isNotBlank() }?.let { k ->
            val freeform = ByteArrayOutputStream()
            freeform.write(buildMp4Atom("mean", ByteArray(4) + "com.apple.iTunes".toByteArray(Charsets.UTF_8)))
            freeform.write(buildMp4Atom("name", ByteArray(4) + "initialkey".toByteArray(Charsets.UTF_8)))
            freeform.write(buildMp4DataAtom(1, k.toByteArray(Charsets.UTF_8)))
            ilstBody.write(buildMp4Atom("----", freeform.toByteArray()))
        }
        tags.coverJpeg?.takeIf { it.isNotEmpty() }?.let { img ->
            val typeCode = if (img.size >= 4 && img[0] == 0x89.toByte() && img[1] == 'P'.code.toByte()) 14 else 13
            ilstBody.write(buildMp4Atom("covr", buildMp4DataAtom(typeCode, img)))
        }

        val hdlrPayload = ByteArrayOutputStream().apply {
            write(ByteArray(4)) // version/flags
            write(ByteArray(4)) // predefined
            write("mdir".toByteArray(Charsets.ISO_8859_1))
            write("appl".toByteArray(Charsets.ISO_8859_1))
            write(ByteArray(12))
            write(0)
        }.toByteArray()
        val metaBody = ByteArrayOutputStream().apply {
            write(ByteArray(4)) // FullBox version/flags
            write(buildMp4Atom("hdlr", hdlrPayload))
            write(buildMp4Atom("ilst", ilstBody.toByteArray()))
        }.toByteArray()
        val newUdta = buildMp4Atom("udta", buildMp4Atom("meta", metaBody))

        // Rebuild moov preserving all non-udta children
        val moovChildren = parseTopLevelMp4Atoms(original, moov.dataOffset, moov.endOffset)
        val moovBody = ByteArrayOutputStream()
        for (c in moovChildren) {
            if (c.type != "udta") {
                moovBody.write(original, c.startOffset, c.endOffset - c.startOffset)
            }
        }
        moovBody.write(newUdta)
        var newMoov = buildMp4Atom("moov", moovBody.toByteArray())

        // If moov precedes mdat, shifting moov's size moves mdat -> update stco/co64 chunk offsets!
        val delta = newMoov.size - (moov.endOffset - moov.startOffset)
        if (mdatIdx > moovIdx && delta != 0) {
            newMoov = shiftMp4ChunkOffsets(newMoov, delta.toLong())
        }

        val out = ByteArrayOutputStream(original.size + delta.coerceAtLeast(0))
        out.write(original, 0, moov.startOffset)
        out.write(newMoov)
        out.write(original, moov.endOffset, original.size - moov.endOffset)
        return out.toByteArray()
    }

    private fun shiftMp4ChunkOffsets(moovBytes: ByteArray, delta: Long): ByteArray {
        val copy = moovBytes.copyOf()
        fun walk(start: Int, end: Int) {
            val atoms = parseTopLevelMp4Atoms(copy, start, end)
            for (a in atoms) {
                when (a.type) {
                    "moov", "trak", "mdia", "minf", "stbl" -> walk(a.dataOffset, a.endOffset)
                    "stco" -> {
                        if (a.dataOffset + 8 <= a.endOffset) {
                            val count = ByteBuffer.wrap(copy, a.dataOffset + 4, 4).order(ByteOrder.BIG_ENDIAN).int
                            var p = a.dataOffset + 8
                            for (i in 0 until count) {
                                if (p + 4 > a.endOffset) break
                                val v = ByteBuffer.wrap(copy, p, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL
                                ByteBuffer.wrap(copy, p, 4).order(ByteOrder.BIG_ENDIAN).putInt((v + delta).toInt())
                                p += 4
                            }
                        }
                    }
                    "co64" -> {
                        if (a.dataOffset + 8 <= a.endOffset) {
                            val count = ByteBuffer.wrap(copy, a.dataOffset + 4, 4).order(ByteOrder.BIG_ENDIAN).int
                            var p = a.dataOffset + 8
                            for (i in 0 until count) {
                                if (p + 8 > a.endOffset) break
                                val v = ByteBuffer.wrap(copy, p, 8).order(ByteOrder.BIG_ENDIAN).long
                                ByteBuffer.wrap(copy, p, 8).order(ByteOrder.BIG_ENDIAN).putLong(v + delta)
                                p += 8
                            }
                        }
                    }
                }
            }
        }
        walk(0, copy.size)
        return copy
    }

    private fun buildMp4DataAtom(typeCode: Int, payload: ByteArray): ByteArray {
        val body = ByteArrayOutputStream(8 + payload.size)
        body.write(beInt(typeCode))
        body.write(beInt(0)) // locale
        body.write(payload)
        return buildMp4Atom("data", body.toByteArray())
    }

    private fun buildMp4Atom(fourcc: String, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(8 + payload.size)
        out.write(beInt(8 + payload.size))
        out.write(fourcc.toByteArray(Charsets.ISO_8859_1))
        out.write(payload)
        return out.toByteArray()
    }

    private fun beInt(v: Int): ByteArray = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(v).array()
    private fun leInt(v: Int): ByteArray = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()
}
