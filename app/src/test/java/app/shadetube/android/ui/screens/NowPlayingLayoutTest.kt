package app.shadetube.android.ui.screens

import app.shadetube.android.playback.LiveAudioFormat
import app.shadetube.android.playback.PlaybackUiState
import app.shadetube.android.youtube.AudioStreamInfo
import app.shadetube.android.youtube.YouTubeMatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NowPlayingLayoutTest {

    @Test
    fun qualityBadgePreservesCodecBitrateAndSampleRateAcrossAllTiers() {
        val state = PlaybackUiState(
            currentMatch = YouTubeMatch(
                videoId = "vid1",
                title = "Здравствуй",
                channel = "Перемотка",
                sourceId = "ytmusic",
            ),
            streamInfo = AudioStreamInfo(
                url = "https://example.invalid/stream",
                codec = "opus",
                bitrateKbps = 146,
            ),
            liveFormat = LiveAudioFormat(
                codec = "OPUS",
                sampleRateHz = 48_000,
                bitrateKbps = 146,
            ),
            isCached = true,
        )

        val spec = buildQualityBadgeSpec(state, cachedLabel = "КЭШ")
        assertFalse(spec.isEmpty)
        assertEquals("YT Music • OPUS 146 kbps • 48 kHz • КЭШ", spec.fullSingleLine())
        assertEquals("YT Music • OPUS 146k • 48 kHz • КЭШ", spec.compactSingleLine())
        assertEquals(
            "YT Music • OPUS 146 kbps" to "48 kHz • КЭШ",
            spec.twoLineSplit(compactCodec = false),
        )
        assertEquals(
            "YT Music • OPUS 146k" to "48 kHz • КЭШ",
            spec.twoLineSplit(compactCodec = true),
        )
    }

    @Test
    fun qualityBadgeHandlesCompactSoundCloudPreviewAndEmptyState() {
        val emptySpec = buildQualityBadgeSpec(PlaybackUiState(), cachedLabel = "КЭШ")
        assertTrue(emptySpec.isEmpty)
        assertEquals("", emptySpec.fullSingleLine())

        val scState = PlaybackUiState(
            streamInfo = AudioStreamInfo(
                url = "https://example.invalid/sc",
                codec = "mp3",
                bitrateKbps = 128,
                source = "soundcloud_preview",
            ),
            liveFormat = LiveAudioFormat(sampleRateHz = 44_100),
            isCached = false,
        )
        val scSpec = buildQualityBadgeSpec(scState, cachedLabel = "КЭШ")
        assertEquals("SC 30s • MP3 128 kbps • 44.1 kHz", scSpec.fullSingleLine())
        assertEquals("SC 30s • MP3 128k • 44.1 kHz", scSpec.compactSingleLine())
        assertEquals("SC 30s • MP3 128 kbps" to "44.1 kHz", scSpec.twoLineSplit())
    }

    @Test
    fun squareArtworkSizeNeverExceedsTightHeightWhenAiDjBannerIsVisible() {
        // Reproduces portrait phone with AI DJ card open: wide slot (364dp) but constrained height (238dp)
        val size = computeSquareArtworkSize(maxWidthDp = 364f, maxHeightDp = 238f, capDp = 360f)
        assertEquals(238f, size, 0.01f)
        assertTrue(size <= 238f)
        assertTrue(size <= 364f)

        // When AI DJ is closed and tall room is available, cap at 360dp
        val tallSize = computeSquareArtworkSize(maxWidthDp = 390f, maxHeightDp = 420f, capDp = 360f)
        assertEquals(360f, tallSize, 0.01f)

        // Degenerate zero/negative bounds never produce negative sizes
        assertEquals(0f, computeSquareArtworkSize(-10f, 120f), 0.01f)
    }

    @Test
    fun aspectFitVideoSizeStaysInsideConstrainedContainer() {
        val (w, h) = computeAspectFitSize(maxWidthDp = 360f, maxHeightDp = 160f, aspectRatio = 16f / 9f)
        assertTrue(w <= 360.01f)
        assertTrue(h <= 160.01f)
        assertEquals(16f / 9f, w / h, 0.01f)
    }
}
