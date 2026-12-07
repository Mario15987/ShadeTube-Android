package app.shadetube.android.spotify

import java.io.ByteArrayOutputStream
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

object Totp {
    fun base32Decode(s: String): ByteArray {
        val out = ByteArrayOutputStream(s.length * 5 / 8 + 1)
        var buffer = 0
        var bits = 0
        for (c in s) {
            val v = when (c) {
                in 'A'..'Z' -> c - 'A'
                in 'a'..'z' -> c - 'a'
                in '2'..'7' -> c - '2' + 26
                else -> -1
            }
            if (v < 0) continue
            buffer = (buffer shl 5) or v
            bits += 5
            if (bits >= 8) {
                bits -= 8
                out.write((buffer ushr bits) and 0xFF)
            }
        }
        return out.toByteArray()
    }

    fun hmacSha1(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(key, "HmacSHA1"))
        return mac.doFinal(data)
    }

    fun generate(
        base32Secret: String,
        unixSeconds: Long,
        digits: Int = 6,
        period: Int = 30,
    ): String {
        val key = base32Decode(base32Secret)
        var counter = unixSeconds / period
        val ctr = ByteArray(8)
        for (i in 7 downTo 0) {
            ctr[i] = (counter and 0xFFL).toByte()
            counter = counter ushr 8
        }
        val mac = hmacSha1(key, ctr)
        val offset = mac.last().toInt() and 0x0F
        val binary = ((mac[offset].toInt() and 0x7F) shl 24) or
            ((mac[offset + 1].toInt() and 0xFF) shl 16) or
            ((mac[offset + 2].toInt() and 0xFF) shl 8) or
            (mac[offset + 3].toInt() and 0xFF)

        var divisor = 1
        repeat(digits) { divisor *= 10 }
        val code = binary % divisor
        return code.toString().padStart(digits, '0')
    }
}
