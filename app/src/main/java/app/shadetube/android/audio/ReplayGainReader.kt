package app.shadetube.android.audio

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.min
import kotlin.math.pow

enum class LoudnessMode(val targetLufs: Double) {
    OFF(0.0),
    QUIET(-19.0),
    NORMAL(-14.0),
    LOUD(-11.0),
}

/**
 * Port of upstream src/audio/ReplayGain.cpp & Player.cpp loudness normalization:
 * Computes playback linear gain from YouTube loudnessDb or local file ReplayGain / R128 tags.
 */
object LoudnessCalculator {
    fun linearGainForYoutube(mode: LoudnessMode, loudnessDb: Double?): Float {
        if (mode == LoudnessMode.OFF || loudnessDb == null || !loudnessDb.isFinite()) return 1.0f
        val maxBoost = if (mode.targetLufs >= -12.0) 8.0 else 4.0
        val gainDb = (mode.targetLufs + 14.0 - loudnessDb).coerceIn(-20.0, maxBoost)
        return 10.0.pow(gainDb / 20.0).toFloat()
    }

    fun linearGainForReplayGain(mode: LoudnessMode, rgTrackGainDb: Double?): Float {
        if (mode == LoudnessMode.OFF || rgTrackGainDb == null || !rgTrackGainDb.isFinite()) return 1.0f
        val maxBoost = if (mode.targetLufs >= -12.0) 8.0 else 4.0
        val gainDb = min(rgTrackGainDb + (mode.targetLufs + 18.0), maxBoost).coerceIn(-20.0, maxBoost)
        return 10.0.pow(gainDb / 20.0).toFloat()
    }

    fun readReplayGainDb(file: File): Double? {
        if (!file.exists() || !file.isFile || file.length() < 32L) return null
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val head = ByteArray(min(file.length(), 131_072L).toInt())
                raf.readFully(head)
                parseFromHeaderBytes(head)
            }
        }.getOrNull()
    }

    fun parseFromHeaderBytes(bytes: ByteArray): Double? {
        if (bytes.size < 16) return null
        // 1. ID3v2 header
        if (bytes[0] == 'I'.code.toByte() && bytes[1] == 'D'.code.toByte() && bytes[2] == '3'.code.toByte()) {
            parseId3v2ReplayGain(bytes)?.let { return it }
        }
        // 2. FLAC VORBIS_COMMENT
        if (bytes[0] == 'f'.code.toByte() && bytes[1] == 'L'.code.toByte() &&
            bytes[2] == 'a'.code.toByte() && bytes[3] == 'C'.code.toByte()
        ) {
            parseFlacReplayGain(bytes)?.let { return it }
        }
        // 3. Ogg Vorbis / Opus
        if (bytes[0] == 'O'.code.toByte() && bytes[1] == 'g'.code.toByte() &&
            bytes[2] == 'g'.code.toByte() && bytes[3] == 'S'.code.toByte()
        ) {
            parseVorbisCommentsInBytes(bytes)?.let { return it }
        }
        // 4. MP4 / M4A freeform atom
        if (bytes.size >= 8 && bytes[4] == 'f'.code.toByte() && bytes[5] == 't'.code.toByte() &&
            bytes[6] == 'y'.code.toByte() && bytes[7] == 'p'.code.toByte()
        ) {
            parseMp4ReplayGain(bytes)?.let { return it }
        }
        return null
    }

    private fun parseId3v2ReplayGain(bytes: ByteArray): Double? {
        if (bytes.size < 10) return null
        val ver = bytes[3].toInt() and 0xFF
        val tagSize = ((bytes[6].toInt() and 0x7F) shl 21) or
            ((bytes[7].toInt() and 0x7F) shl 14) or
            ((bytes[8].toInt() and 0x7F) shl 7) or
            (bytes[9].toInt() and 0x7F)
        val end = min(bytes.size, 10 + tagSize)
        var pos = 10
        while (pos + 10 <= end) {
            val frameId = String(bytes, pos, 4, Charsets.ISO_8859_1)
            if (frameId.all { it == '\u0000' }) break
            val frameSize = if (ver >= 4) {
                ((bytes[pos + 4].toInt() and 0x7F) shl 21) or
                    ((bytes[pos + 5].toInt() and 0x7F) shl 14) or
                    ((bytes[pos + 6].toInt() and 0x7F) shl 7) or
                    (bytes[pos + 7].toInt() and 0x7F)
            } else {
                ByteBuffer.wrap(bytes, pos + 4, 4).order(ByteOrder.BIG_ENDIAN).int
            }
            if (frameSize <= 0 || pos + 10 + frameSize > end) break
            if (frameId == "TXXX") {
                val enc = bytes[pos + 10].toInt() and 0xFF
                val payload = decodeId3Text(bytes, pos + 11, frameSize - 1, enc)
                val nul = payload.indexOf('\u0000')
                if (nul > 0) {
                    val key = payload.substring(0, nul).trim().uppercase(Locale.ROOT)
                    val value = payload.substring(nul + 1).trim()
                    if (key == "REPLAYGAIN_TRACK_GAIN") {
                        parseDbValue(value)?.let { return it }
                    }
                }
            }
            pos += 10 + frameSize
        }
        return null
    }

    private fun decodeId3Text(bytes: ByteArray, offset: Int, len: Int, enc: Int): String {
        if (len <= 0) return ""
        return when (enc) {
            1 -> String(bytes, offset, len, Charsets.UTF_16)
            2 -> String(bytes, offset, len, Charsets.UTF_16BE)
            3 -> String(bytes, offset, len, Charsets.UTF_8)
            else -> String(bytes, offset, len, Charsets.ISO_8859_1)
        }
    }

    private fun parseFlacReplayGain(bytes: ByteArray): Double? {
        var pos = 4
        while (pos + 4 <= bytes.size) {
            val header = bytes[pos].toInt() and 0xFF
            val isLast = (header and 0x80) != 0
            val blockType = header and 0x7F
            val len = ((bytes[pos + 1].toInt() and 0xFF) shl 16) or
                ((bytes[pos + 2].toInt() and 0xFF) shl 8) or
                (bytes[pos + 3].toInt() and 0xFF)
            pos += 4
            if (pos + len > bytes.size) break
            if (blockType == 4) { // VORBIS_COMMENT
                parseVorbisCommentBlock(bytes, pos, len)?.let { return it }
            }
            pos += len
            if (isLast) break
        }
        return null
    }

    private fun parseVorbisCommentBlock(bytes: ByteArray, offset: Int, len: Int): Double? {
        val bb = ByteBuffer.wrap(bytes, offset, len).order(ByteOrder.LITTLE_ENDIAN)
        if (bb.remaining() < 4) return null
        val vendorLen = bb.int
        if (vendorLen < 0 || bb.remaining() < vendorLen + 4) return null
        bb.position(bb.position() + vendorLen)
        val count = bb.int
        for (i in 0 until count.coerceAtMost(256)) {
            if (bb.remaining() < 4) break
            val clen = bb.int
            if (clen < 0 || bb.remaining() < clen) break
            val entry = ByteArray(clen)
            bb.get(entry)
            val s = String(entry, Charsets.UTF_8)
            val eq = s.indexOf('=')
            if (eq > 0) {
                val k = s.substring(0, eq).trim().uppercase(Locale.ROOT)
                val v = s.substring(eq + 1).trim()
                if (k == "REPLAYGAIN_TRACK_GAIN") {
                    parseDbValue(v)?.let { return it }
                } else if (k == "R128_TRACK_GAIN") {
                    val q8 = v.toIntOrNull()
                    if (q8 != null) {
                        val db = q8 / 256.0 + 5.0 // shift -23 LUFS -> -18 LUFS ReplayGain2 ref
                        if (db in -64.0..64.0) return db
                    }
                }
            }
        }
        return null
    }

    private fun parseVorbisCommentsInBytes(bytes: ByteArray): Double? {
        val text = String(bytes, Charsets.ISO_8859_1)
        val rgMatch = Regex("""REPLAYGAIN_TRACK_GAIN=([+-]?\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE).find(text)
        if (rgMatch != null) return parseDbValue(rgMatch.groupValues[1])
        val r128Match = Regex("""R128_TRACK_GAIN=([+-]?\d+)""", RegexOption.IGNORE_CASE).find(text)
        if (r128Match != null) {
            val q8 = r128Match.groupValues[1].toIntOrNull() ?: return null
            val db = q8 / 256.0 + 5.0
            if (db in -64.0..64.0) return db
        }
        return null
    }

    private fun parseMp4ReplayGain(bytes: ByteArray): Double? {
        val text = String(bytes, Charsets.ISO_8859_1)
        val idx = text.indexOf("replaygain_track_gain", ignoreCase = true)
        if (idx < 0) return null
        val tail = text.substring(idx, min(text.length, idx + 128))
        val m = Regex("""([+-]?\d+(?:\.\d+)?)\s*dB""", RegexOption.IGNORE_CASE).find(tail)
        return m?.groupValues?.get(1)?.let(::parseDbValue)
    }

    fun parseDbValue(raw: String): Double? {
        val cleaned = raw.trim().removeSuffix("dB").removeSuffix("db").removeSuffix("DB").trim()
        val v = cleaned.toDoubleOrNull() ?: return null
        return v.takeIf { it in -64.0..64.0 }
    }
}
