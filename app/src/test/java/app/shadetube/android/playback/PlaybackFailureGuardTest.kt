package app.shadetube.android.playback

import app.shadetube.android.model.AlbumRef
import app.shadetube.android.model.ArtistRef
import app.shadetube.android.model.Track
import app.shadetube.android.smart.AiFilterMode
import app.shadetube.android.smart.ContentFilterEvaluator
import app.shadetube.android.youtube.RateLimitException
import app.shadetube.android.youtube.StreamRefusedError
import app.shadetube.android.youtube.VideoUnplayableException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.UnknownHostException

class PlaybackFailureGuardTest {

    private fun stintTrack(index: Int, explicit: Boolean = true): Track = Track(
        id = "yt:stintTrack$index",
        name = "Трек #$index",
        artists = listOf(ArtistRef("ytm:artist:stint", "СТИНТ")),
        album = AlbumRef("ytm:album:chel30", "Чел, тебе 30"),
        durationMs = 185_000,
        explicit = explicit,
        playable = true,
        videoId = "stintVid00$index",
        source = "ytmusic",
    )

    @Test
    fun circuitBreakerHaltsAlbumCascadeAfterConsecutiveFailures() {
        var now = 1_000L
        val guard = PlaybackCircuitBreaker(
            maxAutoSkipsBeforeTrip = 1,
            rapidWindowMs = 25_000L,
            autoSkipDelayMs = 850L,
            nowMs = { now },
        )

        // Track 1 fails: allow a single guarded auto-skip (850ms cooldown, not instant)
        val d1 = guard.recordError(
            trackId = "yt:stint1",
            kind = PlaybackFailureKind.STREAM_UNAVAILABLE,
            hasNextTrack = true,
        )
        assertTrue(d1 is CircuitBreakerDecision.AutoSkip)
        assertEquals(1, (d1 as CircuitBreakerDecision.AutoSkip).consecutiveCount)
        assertEquals(850L, d1.delayMs)

        // Track 2 fails 1s later: circuit breaker MUST trip and stop auto-skipping the rest of the album
        now += 1_000L
        val d2 = guard.recordError(
            trackId = "yt:stint2",
            kind = PlaybackFailureKind.STREAM_UNAVAILABLE,
            hasNextTrack = true,
        )
        assertTrue(d2 is CircuitBreakerDecision.StopAndNotify)
        assertTrue((d2 as CircuitBreakerDecision.StopAndNotify).tripped)
        assertEquals(2, d2.consecutiveCount)

        // Confirmed sustained playback resets the streak
        guard.recordSustainedPlaybackConfirmed()
        assertEquals(0, guard.currentFailureStreak)
        now += 5_000L
        val d3 = guard.recordError(
            trackId = "yt:stint3",
            kind = PlaybackFailureKind.STREAM_UNAVAILABLE,
            hasNextTrack = true,
        )
        assertTrue(d3 is CircuitBreakerDecision.AutoSkip)
    }

    @Test
    fun networkErrorStopsImmediatelyWithoutSkippingTracks() {
        val guard = PlaybackCircuitBreaker()
        val d = guard.recordError(
            trackId = "yt:stint1",
            kind = PlaybackFailureKind.NETWORK_ERROR,
            hasNextTrack = true,
        )
        assertTrue(d is CircuitBreakerDecision.StopAndNotify)
        assertFalse((d as CircuitBreakerDecision.StopAndNotify).tripped)
    }

    @Test
    fun contentFilterGuardPreventsSilentExplicitAlbumSkip() {
        val guard = PlaybackCircuitBreaker(maxAutoSkipsBeforeTrip = 1)
        val track = stintTrack(1, explicit = true)

        val reason = ContentFilterEvaluator.blockReason(
            track = track,
            skipExplicit = true,
            aiFilterMode = AiFilterMode.OFF,
            aiArtistsLower = emptySet(),
            blacklistedTrackIds = emptySet(),
            blacklistedArtistsLower = emptySet(),
            snoozedTrackIds = emptySet(),
        )
        assertEquals("explicit", reason)

        // Explicitly tapping an explicit track must stop & notify instead of silently skipping the album
        val explicitDecision = guard.recordFilterSkip(hasNextTrack = true, wasExplicitUserSelection = true)
        assertTrue(explicitDecision is CircuitBreakerDecision.StopAndNotify)

        // Auto-advancing into consecutive filtered tracks trips after 1 skip
        guard.reset()
        val auto1 = guard.recordFilterSkip(hasNextTrack = true, wasExplicitUserSelection = false)
        assertTrue(auto1 is CircuitBreakerDecision.AutoSkip)
        val auto2 = guard.recordFilterSkip(hasNextTrack = true, wasExplicitUserSelection = false)
        assertTrue(auto2 is CircuitBreakerDecision.StopAndNotify)
        assertTrue((auto2 as CircuitBreakerDecision.StopAndNotify).tripped)
    }

    @Test
    fun silentInstantEndDetectionFlagsBrokenZeroAudioTransitions() {
        val guard = PlaybackCircuitBreaker()
        // Multi-minute track ends in 200ms with 0 position -> broken silent stream
        assertTrue(
            guard.isSilentInstantEnd(
                expectedDurationMs = 185_000L,
                actuallyPlayedAudioMs = 200L,
                lastObservedPositionMs = 0L,
            ),
        )
        // Track actually played to completion -> normal end
        assertFalse(
            guard.isSilentInstantEnd(
                expectedDurationMs = 185_000L,
                actuallyPlayedAudioMs = 180_000L,
                lastObservedPositionMs = 184_500L,
            ),
        )
        // Very short interlude (< 10s) -> never flagged
        assertFalse(
            guard.isSilentInstantEnd(
                expectedDurationMs = 4_000L,
                actuallyPlayedAudioMs = 1_000L,
                lastObservedPositionMs = 2_000L,
            ),
        )
    }

    @Test
    fun failureClassifierAndDiagnosticLogCaptureRootCauses() {
        // 1. Age/login restricted video via service bridge signal (when MediaController strips cause)
        val signal = ServiceFailureSignal(
            trackId = "yt:stintTrack1",
            sourceLabel = "ytmusic",
            mediaId = "stintVid001",
            errorCode = 2000,
            errorName = "ERROR_CODE_IO_UNSPECIFIED",
            exceptionClass = "VideoUnplayableException",
            detail = "Video 'stintVid001' unavailable (LOGIN_REQUIRED: Sign in to confirm your age)",
        )
        val (kind1, detail1) = PlaybackFailureClassifier.classify(
            throwable = RuntimeException("Source error"),
            errorCode = 2000,
            signal = signal,
        )
        assertEquals(PlaybackFailureKind.STREAM_UNAVAILABLE, kind1)
        assertTrue(detail1.contains("LOGIN_REQUIRED"))

        // 2. Network error
        val (kindNet, _) = PlaybackFailureClassifier.classify(UnknownHostException("Unable to resolve host"))
        assertEquals(PlaybackFailureKind.NETWORK_ERROR, kindNet)

        // 3. Decoder error via Media3 error code
        val (kindDec, _) = PlaybackFailureClassifier.classify(RuntimeException("codec failed"), errorCode = 4003)
        assertEquals(PlaybackFailureKind.DECODER_ERROR, kindDec)

        // 4. Rate limit / source error
        val (kindSrc, _) = PlaybackFailureClassifier.classify(RateLimitException("YouTube rate limit exceeded (429)"))
        assertEquals(PlaybackFailureKind.SOURCE_ERROR, kindSrc)

        // 5. HTTP 403 refusal
        val (kind403, _) = PlaybackFailureClassifier.classify(StreamRefusedError("YouTube refused stream (HTTP 403)"))
        assertEquals(PlaybackFailureKind.STREAM_UNAVAILABLE, kind403)

        // 6. Diagnostic log recording and formatting
        val log = PlaybackDiagnosticLog(context = null)
        val t = stintTrack(1)
        log.record(
            track = t,
            sourceLabel = "YouTube Music",
            mediaId = t.videoId,
            kind = kind1,
            errorCode = 2000,
            detail = detail1,
            actionTaken = "CIRCUIT_BREAKER_HALT",
            consecutiveCount = 2,
        )
        assertEquals(1, log.entries.value.size)
        val report = log.formatReport()
        assertTrue(report.contains("Чел, тебе 30"))
        assertTrue(report.contains("СТИНТ"))
        assertTrue(report.contains("CIRCUIT_BREAKER_HALT"))
        log.clear()
        assertTrue(log.entries.value.isEmpty())
    }
}
