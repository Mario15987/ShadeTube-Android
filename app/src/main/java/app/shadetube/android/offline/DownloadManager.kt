package app.shadetube.android.offline

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import app.shadetube.android.core.HttpClient
import app.shadetube.android.core.SettingsRepository
import app.shadetube.android.db.DownloadDao
import app.shadetube.android.db.DownloadEntity
import app.shadetube.android.lyrics.LyricsRepository
import app.shadetube.android.model.Track
import app.shadetube.android.model.bestUrl
import app.shadetube.android.playback.AudioCacheManager
import app.shadetube.android.youtube.InnerTubeClient
import app.shadetube.android.youtube.MatchService
import app.shadetube.android.youtube.SponsorBlockClient
import app.shadetube.android.youtube.SponsorSegment
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt

enum class DownloadFormat { ORIGINAL_M4A, HIGH_320 }

/**
 * Offline Download Manager:
 * - Saves tracks to Music/ShadeTube/<Artist>/<Album>/<Track> - <Title>.<ext> (plus MediaStore index)
 * - Supports Original M4A or 320 kbps transcode (AAC-LC M4A / native MP3 when source is MP3)
 * - Reuses completely cached AudioCache tracks with zero extra network traffic
 * - Cuts SponsorBlock segments in PCM with 8 ms raised-cosine splice fades when enabled
 * - Embeds tags, cover JPEG, and lyrics via binary TagWriter + sidecar .lrc
 */
class DownloadManager(
    private val context: Context,
    private val http: HttpClient,
    private val settingsRepo: SettingsRepository,
    private val matchService: MatchService,
    private val audioCache: AudioCacheManager,
    private val sponsorBlock: SponsorBlockClient,
    private val lyricsRepo: LyricsRepository,
    private val downloadDao: DownloadDao,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true }
    private val concurrency = Semaphore(2)

    val downloads: Flow<List<DownloadEntity>> = downloadDao.observeAll()

    private val _progress = MutableStateFlow<Map<String, Float>>(emptyMap())
    val progress: StateFlow<Map<String, Float>> = _progress.asStateFlow()

    val rootDir: File
        get() {
            val base = context.getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: context.filesDir
            return File(base, "ShadeTube").apply { mkdirs() }
        }

    suspend fun getCompletedFile(trackId: String): File? {
        val entity = downloadDao.getById(trackId) ?: return null
        if (entity.status != STATUS_DONE || entity.filePath.isEmpty()) return null
        val f = File(entity.filePath)
        return if (f.exists() && f.length() > 1024L) f else null
    }

    fun enqueue(
        track: Track,
        format: DownloadFormat = DownloadFormat.ORIGINAL_M4A,
        cutSponsorBlock: Boolean = settingsRepo.settings.value.sponsorBlockEnabled,
        synced: Boolean = false,
    ) {
        scope.launch {
            val existing = downloadDao.getById(track.id)
            if (existing != null && existing.status == STATUS_DONE && File(existing.filePath).exists()) {
                if (synced && !existing.synced) {
                    downloadDao.upsert(existing.copy(synced = true))
                }
                return@launch
            }
            val now = System.currentTimeMillis() / 1000L
            downloadDao.upsert(
                DownloadEntity(
                    trackId = track.id,
                    trackJson = json.encodeToString(track),
                    status = STATUS_QUEUED,
                    format = if (format == DownloadFormat.HIGH_320) "320k" else "m4a",
                    synced = synced,
                    updatedAtSec = now,
                ),
            )
            runDownload(track, format, cutSponsorBlock, synced)
        }
    }

    fun enqueueAll(
        tracks: List<Track>,
        format: DownloadFormat = DownloadFormat.ORIGINAL_M4A,
        cutSponsorBlock: Boolean = settingsRepo.settings.value.sponsorBlockEnabled,
        synced: Boolean = false,
    ) {
        for (t in tracks.filter { it.playable }) {
            enqueue(t, format, cutSponsorBlock, synced)
        }
    }

    suspend fun removeDownload(trackId: String) = withContext(Dispatchers.IO) {
        val entity = downloadDao.getById(trackId)
        if (entity != null && entity.filePath.isNotEmpty()) {
            val f = File(entity.filePath)
            runCatching { f.delete() }
            runCatching { File(f.parentFile, "${f.nameWithoutExtension}.lrc").delete() }
        }
        downloadDao.delete(trackId)
        _progress.update { it - trackId }
    }

    fun retryFailed() {
        scope.launch {
            val all = downloadDao.getAll().filter { it.status == STATUS_FAILED }
            for (e in all) {
                val track = runCatching { json.decodeFromString<Track>(e.trackJson) }.getOrNull() ?: continue
                val fmt = if (e.format == "320k" || e.format == "mp3") DownloadFormat.HIGH_320 else DownloadFormat.ORIGINAL_M4A
                runDownload(track, fmt, settingsRepo.settings.value.sponsorBlockEnabled, e.synced)
            }
        }
    }

    fun decodeTrack(entity: DownloadEntity): Track? =
        runCatching { json.decodeFromString<Track>(entity.trackJson) }.getOrNull()

    private suspend fun runDownload(
        track: Track,
        format: DownloadFormat,
        cutSponsorBlock: Boolean,
        synced: Boolean,
    ) {
        concurrency.withPermit {
            val now = System.currentTimeMillis() / 1000L
            _progress.update { it + (track.id to 0.02f) }
            downloadDao.upsert(
                DownloadEntity(
                    trackId = track.id,
                    trackJson = json.encodeToString(track),
                    status = STATUS_DOWNLOADING,
                    format = if (format == DownloadFormat.HIGH_320) "320k" else "m4a",
                    synced = synced,
                    updatedAtSec = now,
                ),
            )

            val rawTmp = File(context.cacheDir, "dl_raw_${track.id.hashCode()}_${System.nanoTime()}.tmp")
            try {
                val resolved = matchService.resolveForPlayback(track, lowQuality = false, refresh = false)
                val stream = resolved.stream
                val isNativeMp3 = stream.mimeType.contains("mpeg", ignoreCase = true) ||
                    stream.codec.contains("mp3", ignoreCase = true)
                val isNativeM4a = stream.mimeType.contains("mp4", ignoreCase = true) ||
                    stream.codec.contains("mp4a", ignoreCase = true)

                // Step 1: Copy from AudioCache if completely cached, otherwise stream over HTTP
                val copiedFromCache = audioCache.exportCompleteCachedTrack(track.id, rawTmp)
                if (!copiedFromCache) {
                    downloadUrlToFile(stream.url, rawTmp) { frac ->
                        _progress.update { it + (track.id to (0.05f + frac * 0.65f)) }
                    }
                } else {
                    _progress.update { it + (track.id to 0.70f) }
                }

                // Step 2: SponsorBlock segments (YouTube & YT Music streams only)
                val segments = if (cutSponsorBlock &&
                    resolved.match.videoId.isNotEmpty() &&
                    !resolved.match.videoId.startsWith("sc:") &&
                    !resolved.match.videoId.startsWith("local:")
                ) {
                    val cats = settingsRepo.settings.value.sponsorBlockCategories.toList()
                    val rawSegs = sponsorBlock.fetchSegments(resolved.match.videoId, cats)
                    SponsorBlockClient.normalize(rawSegs, track.durationMs.toLong())
                } else {
                    emptyList()
                }
                val cutMsTotal = segments.sumOf { (it.endMs - it.startMs).coerceAtLeast(0L) }.toInt()

                // Step 3: Build destination Artist/Album/Track - Title.ext
                val artistDir = sanitizePathPart(track.artists.firstOrNull()?.name ?: "Unknown Artist")
                val albumDir = sanitizePathPart(track.album.name.ifBlank { "Singles" })
                val numPrefix = if (track.trackNumber > 0) "%02d - ".format(java.util.Locale.US, track.trackNumber) else ""
                val baseName = sanitizePathPart("$numPrefix${track.name}")
                val targetFolder = File(File(rootDir, artistDir), albumDir).apply { mkdirs() }

                val needsPcmProcess = segments.isNotEmpty() ||
                    (format == DownloadFormat.HIGH_320 && !isNativeMp3) ||
                    (!isNativeM4a && !isNativeMp3)

                val outExt = if (!needsPcmProcess && isNativeMp3) "mp3" else "m4a"
                val destFile = File(targetFolder, "$baseName.$outExt")

                _progress.update { it + (track.id to 0.75f) }
                if (needsPcmProcess) {
                    transcodeWithSponsorCut(
                        inputFile = rawTmp,
                        outputM4a = destFile,
                        cutSegments = segments,
                        bitrateBps = 320_000,
                    )
                } else {
                    rawTmp.copyTo(destFile, overwrite = true)
                }

                _progress.update { it + (track.id to 0.90f) }

                // Step 4: Download cover JPEG & fetch lyrics, then embed via binary TagWriter
                val coverBytes = track.album.images.bestUrl(640)?.let { url ->
                    runCatching {
                        val res = http.getBytesLimited(url, maxBytes = 2 * 1024 * 1024, timeoutMs = 12_000L)
                        res.bytes.takeIf { res.isSuccess && it.isNotEmpty() }
                    }.getOrNull()
                }
                val lyricsData = runCatching { lyricsRepo.getLyrics(track) }.getOrNull()
                val lrcText = lyricsData?.let { data ->
                    if (data.synced) {
                        data.lines.filter { it.timeMs >= 0 }.joinToString("\n") { line ->
                            val mm = line.timeMs / 60_000
                            val ss = (line.timeMs % 60_000) / 1000
                            val cs = (line.timeMs % 1000) / 10
                            "[%02d:%02d.%02d]%s".format(java.util.Locale.US, mm, ss, cs, line.text)
                        }
                    } else {
                        data.lines.joinToString("\n") { it.text }
                    }
                }
                if (!lrcText.isNullOrBlank()) {
                    runCatching { File(targetFolder, "$baseName.lrc").writeText(lrcText) }
                }

                val tags = AudioTagData(
                    title = track.name,
                    artist = track.artistLine,
                    albumArtist = track.artists.firstOrNull()?.name,
                    album = track.album.name,
                    trackNumber = track.trackNumber.takeIf { it > 0 },
                    lyrics = lrcText,
                    coverJpeg = coverBytes,
                )
                TagWriter.writeTags(destFile, tags, mergeWithExisting = false)

                // Step 5: Export copy to shared MediaStore Music/ShadeTube on Android 10+ for system visibility
                mirrorToMediaStore(destFile, artistDir, albumDir, outExt)

                downloadDao.upsert(
                    DownloadEntity(
                        trackId = track.id,
                        trackJson = json.encodeToString(track),
                        status = STATUS_DONE,
                        filePath = destFile.absolutePath,
                        sizeBytes = destFile.length(),
                        format = outExt,
                        cutSegments = segments.size,
                        cutMs = cutMsTotal,
                        synced = synced,
                        error = "",
                        updatedAtSec = System.currentTimeMillis() / 1000L,
                    ),
                )
                _progress.update { it - track.id }
            } catch (e: Exception) {
                downloadDao.upsert(
                    DownloadEntity(
                        trackId = track.id,
                        trackJson = json.encodeToString(track),
                        status = STATUS_FAILED,
                        format = if (format == DownloadFormat.HIGH_320) "320k" else "m4a",
                        synced = synced,
                        error = e.message ?: "Download failed",
                        updatedAtSec = System.currentTimeMillis() / 1000L,
                    ),
                )
                _progress.update { it - track.id }
            } finally {
                runCatching { rawTmp.delete() }
            }
        }
    }

    private fun downloadUrlToFile(url: String, dest: File, onProgress: (Float) -> Unit) {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", InnerTubeClient.VISIONOS_USER_AGENT)
            .build()
        http.callFactory.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code}")
            val body = resp.body
            val total = body.contentLength()
            dest.parentFile?.mkdirs()
            FileOutputStream(dest).use { out ->
                body.byteStream().use { input ->
                    val buf = ByteArray(32_768)
                    var readTotal = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        readTotal += n
                        if (total > 0L) {
                            onProgress((readTotal.toFloat() / total.toFloat()).coerceIn(0f, 1f))
                        }
                    }
                }
            }
        }
    }

    /**
     * Hardware-accelerated MediaExtractor -> MediaCodec PCM -> SponsorBlock cut with 8 ms raised-cosine
     * splice fades -> MediaCodec 320 kbps AAC-LC -> MediaMuxer M4A.
     */
    private fun transcodeWithSponsorCut(
        inputFile: File,
        outputM4a: File,
        cutSegments: List<SponsorSegment>,
        bitrateBps: Int,
    ) {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        try {
            extractor.setDataSource(inputFile.absolutePath)
            var trackIdx = -1
            var inFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/")) {
                    trackIdx = i
                    inFormat = f
                    break
                }
            }
            require(trackIdx >= 0 && inFormat != null) { "No audio track in stream" }
            extractor.selectTrack(trackIdx)

            val inMime = inFormat.getString(MediaFormat.KEY_MIME)!!
            val sampleRate = inFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceIn(8_000, 96_000)
            val channels = inFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 2)

            decoder = MediaCodec.createDecoderByType(inMime).apply {
                configure(inFormat, null, null, 0)
                start()
            }

            val encFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 65_536)
            }
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }

            outputM4a.parentFile?.mkdirs()
            val tmpOut = File(outputM4a.parentFile, "${outputM4a.name}.enc")
            val mux = MediaMuxer(tmpOut.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = mux
            var muxTrackIdx = -1

            // Build sorted kept sample intervals (invert SponsorBlock cut ranges)
            val cutIntervals = cutSegments.map {
                ((it.startMs * sampleRate) / 1000L) to ((it.endMs * sampleRate) / 1000L)
            }.sortedBy { it.first }
            val spliceFrames = ((sampleRate * 8) / 1000).coerceAtLeast(16) // 8 ms raised-cosine splice

            val decInfo = MediaCodec.BufferInfo()
            val encInfo = MediaCodec.BufferInfo()
            var decInputDone = false
            var decOutputDone = false
            var encOutputDone = false
            var inFrameCursor = 0L
            var outFrameCursor = 0L

            fun drainEncoder(endOfStream: Boolean) {
                while (true) {
                    val outIdx = encoder.dequeueOutputBuffer(encInfo, if (endOfStream) 10_000 else 0)
                    when {
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            muxTrackIdx = mux.addTrack(encoder.outputFormat)
                            mux.start()
                            muxerStarted = true
                        }
                        outIdx >= 0 -> {
                            val outBuf = encoder.getOutputBuffer(outIdx)
                            if (outBuf != null && encInfo.size > 0 &&
                                (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && muxerStarted
                            ) {
                                outBuf.position(encInfo.offset)
                                outBuf.limit(encInfo.offset + encInfo.size)
                                mux.writeSampleData(muxTrackIdx, outBuf, encInfo)
                            }
                            encoder.releaseOutputBuffer(outIdx, false)
                            if ((encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                encOutputDone = true
                                return
                            }
                        }
                        else -> return
                    }
                }
            }

            fun feedEncoder(pcmBytes: ByteArray, length: Int, ptsUs: Long) {
                var off = 0
                while (off < length) {
                    drainEncoder(false)
                    val idx = encoder.dequeueInputBuffer(10_000)
                    if (idx >= 0) {
                        val buf = encoder.getInputBuffer(idx)!!
                        buf.clear()
                        val chunk = min(buf.remaining(), length - off)
                        buf.put(pcmBytes, off, chunk)
                        val chunkPts = ptsUs + ((off / (channels * 2)) * 1_000_000L / sampleRate)
                        encoder.queueInputBuffer(idx, 0, chunk, chunkPts, 0)
                        off += chunk
                    }
                }
            }

            while (!decOutputDone) {
                if (!decInputDone) {
                    val inIdx = decoder.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val inBuf = decoder.getInputBuffer(inIdx)!!
                        val read = extractor.readSampleData(inBuf, 0)
                        if (read < 0) {
                            decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            decInputDone = true
                        } else {
                            decoder.queueInputBuffer(inIdx, 0, read, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIdx = decoder.dequeueOutputBuffer(decInfo, 10_000)
                if (outIdx >= 0) {
                    val outBuf = decoder.getOutputBuffer(outIdx)
                    if (outBuf != null && decInfo.size > 0) {
                        outBuf.position(decInfo.offset)
                        outBuf.limit(decInfo.offset + decInfo.size)
                        val ordered = outBuf.order(ByteOrder.LITTLE_ENDIAN)
                        val frameCount = decInfo.size / (channels * 2)
                        val keptOut = ByteArray(decInfo.size)
                        var keptPos = 0

                        for (f in 0 until frameCount) {
                            val frameNum = inFrameCursor + f
                            val cutGain = spliceGainForFrame(frameNum, cutIntervals, spliceFrames)
                            if (cutGain <= 0f) {
                                // Skip cut SponsorBlock frame
                                ordered.position(ordered.position() + channels * 2)
                                continue
                            }
                            for (c in 0 until channels) {
                                val s = ordered.short
                                val scaled = if (cutGain >= 0.999f) s else (s * cutGain).roundToInt().coerceIn(-32768, 32767).toShort()
                                keptOut[keptPos++] = (scaled.toInt() and 0xFF).toByte()
                                keptOut[keptPos++] = ((scaled.toInt() ushr 8) and 0xFF).toByte()
                            }
                        }
                        inFrameCursor += frameCount
                        if (keptPos > 0) {
                            val ptsUs = (outFrameCursor * 1_000_000L) / sampleRate
                            feedEncoder(keptOut, keptPos, ptsUs)
                            outFrameCursor += keptPos / (channels * 2)
                        }
                    }
                    decoder.releaseOutputBuffer(outIdx, false)
                    if ((decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        decOutputDone = true
                    }
                }
                drainEncoder(false)
            }

            // Signal EOS to encoder
            var signaled = false
            while (!signaled) {
                val idx = encoder.dequeueInputBuffer(10_000)
                if (idx >= 0) {
                    encoder.queueInputBuffer(idx, 0, 0, (outFrameCursor * 1_000_000L) / sampleRate, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    signaled = true
                } else {
                    drainEncoder(false)
                }
            }
            while (!encOutputDone) {
                drainEncoder(true)
            }

            if (muxerStarted) {
                muxer.stop()
                muxerStarted = false
            }
            muxer.release()
            muxer = null

            if (!tmpOut.renameTo(outputM4a)) {
                tmpOut.copyTo(outputM4a, overwrite = true)
                tmpOut.delete()
            }
        } finally {
            runCatching { decoder?.stop(); decoder?.release() }
            runCatching { encoder?.stop(); encoder?.release() }
            runCatching { if (muxerStarted) muxer?.stop(); muxer?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun mirrorToMediaStore(file: File, artistDir: String, albumDir: String, ext: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        runCatching {
            val mime = if (ext == "mp3") "audio/mpeg" else "audio/mp4"
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, file.name)
                put(MediaStore.Audio.Media.MIME_TYPE, mime)
                put(MediaStore.Audio.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MUSIC}/ShadeTube/$artistDir/$albumDir")
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values) ?: return
            context.contentResolver.openOutputStream(uri)?.use { out ->
                file.inputStream().use { it.copyTo(out) }
            }
            values.clear()
            values.put(MediaStore.Audio.Media.IS_PENDING, 0)
            context.contentResolver.update(uri, values, null, null)
        }
    }

    companion object {
        const val STATUS_QUEUED = "queued"
        const val STATUS_DOWNLOADING = "downloading"
        const val STATUS_DONE = "done"
        const val STATUS_FAILED = "failed"

        fun sanitizePathPart(raw: String): String {
            val clean = raw.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().trimEnd('.')
            return clean.ifEmpty { "Unknown" }.take(80)
        }

        /**
         * Returns 0f inside a cut SponsorBlock interval, a smooth 8 ms raised-cosine fade-out/in
         * immediately bordering each cut boundary, and 1f elsewhere.
         */
        fun spliceGainForFrame(
            frame: Long,
            cutIntervals: List<Pair<Long, Long>>,
            spliceFrames: Int,
        ): Float {
            for ((start, end) in cutIntervals) {
                if (frame in start until end) return 0f
                if (frame in (start - spliceFrames) until start) {
                    val u = (frame - (start - spliceFrames)).toDouble() / spliceFrames.toDouble()
                    return (0.5 * (1.0 + cos(PI * u))).toFloat()
                }
                if (frame in end until (end + spliceFrames)) {
                    val u = (frame - end).toDouble() / spliceFrames.toDouble()
                    return (0.5 * (1.0 - cos(PI * u))).toFloat()
                }
            }
            return 1f
        }
    }
}
