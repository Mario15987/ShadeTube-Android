package app.shadetube.android.youtube

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SponsorBlockTest {
    @Test
    fun parsesHashBucketAndMergesCloseSegments() {
        val json = """
            [
              {"videoID":"otherVideoId","segments":[{"segment":[1.0,10.0],"category":"sponsor","actionType":"skip"}]},
              {"videoID":"abc12345678","segments":[
                {"segment":[0.0,4.0],"category":"music_offtopic","actionType":"skip","videoDuration":200.0},
                {"segment":[4.3,8.0],"category":"intro","actionType":"skip","videoDuration":200.0},
                {"segment":[50.0,50.5],"category":"sponsor","actionType":"skip","videoDuration":200.0}
              ]}
            ]
        """.trimIndent()
        val parsed = SponsorBlockClient.parseResponse(json, "abc12345678")
        assertEquals(3, parsed.size)

        val normalized = SponsorBlockClient.normalize(parsed, 200_000L)
        assertEquals(1, normalized.size)
        assertEquals(0L, normalized[0].startMs)
        assertEquals(8000L, normalized[0].endMs)
    }

    @Test
    fun trackerSkipsOnceAndRearmsOnSeekBack() {
        val tracker = SponsorBlockTracker()
        tracker.setVideo(
            "abc12345678",
            listOf(SponsorSegment(10_000L, 20_000L, "music_offtopic")),
            120_000L,
        )
        assertNull(tracker.check(5_000L))
        assertEquals(20_000L, tracker.check(11_000L))
        assertNull(tracker.check(12_000L))
        // Seek back before segment
        assertNull(tracker.check(8_000L))
        assertEquals(20_000L, tracker.check(10_500L))
    }
}
