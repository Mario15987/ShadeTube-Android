package app.shadetube.android.spotify

import org.junit.Assert.assertEquals
import org.junit.Test

class TotpTest {
    @Test
    fun rfc6238Sha1Vector() {
        // RFC 6238 test secret ASCII "12345678901234567890" -> Base32 "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ"
        val secret = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ"
        assertEquals("94287082", Totp.generate(secret, 59L, digits = 8, period = 30))
        assertEquals("07081804", Totp.generate(secret, 1111111109L, digits = 8, period = 30))
    }

    @Test
    fun parseSpDcExtractsCookie() {
        val token = "AQD1234567890abcdefghijklmnopqrstuvwxyz1234567890"
        val raw = "foo=bar; sp_dc=$token; path=/"
        assertEquals(token, SpotifyAuth.parseSpDc(raw))
        assertEquals(token, SpotifyAuth.extractCookie(raw, "sp_dc"))
        assertEquals(token, SpotifyAuth.parseSpDc(token))
        assertEquals(
            token,
            SpotifyAuth.parseSpDc(".spotify.com\tTRUE\t/\tTRUE\t1800000000\tsp_dc\t$token"),
        )
        assertEquals("", SpotifyAuth.parseSpDc("short"))
    }

    @Test
    fun ignoresNonSpDcCookiesFromWebView() {
        // Pre-login cookies set by accounts.spotify.com (>= 40 chars) must NEVER match as sp_dc
        val spT = "sp_t=550e8400-e29b-41d4-a716-446655440000"
        val spLanding = "sp_landing=https%3A%2F%2Fopen.spotify.com%2F%3Fsp_cid%3D1234567890abcdef"
        val combined = "$spT; $spLanding"

        assertEquals("", SpotifyAuth.extractCookie(spT, "sp_dc"))
        assertEquals("", SpotifyAuth.extractCookie(spLanding, "sp_dc"))
        assertEquals("", SpotifyAuth.extractCookie(combined, "sp_dc"))
        assertEquals("", SpotifyAuth.parseSpDc(spT))
        assertEquals("", SpotifyAuth.parseSpDc(spLanding))
        assertEquals("", SpotifyAuth.parseSpDc(combined))
    }
}
