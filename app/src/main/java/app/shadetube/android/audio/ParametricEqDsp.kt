package app.shadetube.android.audio

import kotlinx.serialization.Serializable
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

@Serializable
enum class PeqFilterType { PEAKING, LOW_SHELF, HIGH_SHELF, LOW_PASS, HIGH_PASS }

@Serializable
data class PeqFilterSpec(
    val enabled: Boolean = true,
    val type: PeqFilterType = PeqFilterType.PEAKING,
    val freqHz: Double = 1000.0,
    val gainDb: Double = 0.0,
    val q: Double = 0.70710678,
)

@Serializable
data class PeqProfile(
    val name: String = "",
    val source: String = "",
    val preampDb: Double = 0.0,
    val filters: List<PeqFilterSpec> = emptyList(),
)

data class PeqParseResult(
    val profile: PeqProfile,
    val skippedGraphicEq: Boolean = false,
    val skippedChannelFilters: Int = 0,
)

/**
 * Port of upstream src/audio/ParametricEq.cpp:
 * Up to 20 double-precision RBJ biquads (PK/LS/HS/LP/HP) with 1/48-octave
 * peak headroom protection and full Equalizer APO / ParametricEQ.txt parser.
 */
class ParametricEqDsp {
    private var sampleRate = 48_000
    private var channels = 2
    private var enabled = false
    private var profile = PeqProfile()

    private var activeCount = 0
    private val b0 = DoubleArray(MAX_FILTERS)
    private val b1 = DoubleArray(MAX_FILTERS)
    private val b2 = DoubleArray(MAX_FILTERS)
    private val a1 = DoubleArray(MAX_FILTERS)
    private val a2 = DoubleArray(MAX_FILTERS)
    private val z1 = DoubleArray(MAX_FILTERS * MAX_CHANNELS)
    private val z2 = DoubleArray(MAX_FILTERS * MAX_CHANNELS)
    private var preGain = 1.0
    private var appliedPreampDb = 0.0

    fun configure(sampleRate: Int, channels: Int) {
        this.sampleRate = sampleRate.coerceAtLeast(8_000)
        this.channels = channels.coerceIn(1, MAX_CHANNELS)
        reset()
        recompute()
    }

    fun reset() {
        z1.fill(0.0)
        z2.fill(0.0)
    }

    fun setProfile(enabled: Boolean, profile: PeqProfile) {
        this.enabled = enabled
        this.profile = profile
        recompute()
    }

    fun appliedPreampDb(): Double = appliedPreampDb

    fun process(interleaved: FloatArray, frameCount: Int) {
        if (!enabled || activeCount == 0) return
        val chCount = channels
        val totalSamples = frameCount * chCount
        val g = preGain.toFloat()
        if (abs(g - 1f) > 1e-6f) {
            for (i in 0 until totalSamples) interleaved[i] *= g
        }
        for (fIdx in 0 until activeCount) {
            val cb0 = b0[fIdx]
            val cb1 = b1[fIdx]
            val cb2 = b2[fIdx]
            val ca1 = a1[fIdx]
            val ca2 = a2[fIdx]
            val base = fIdx * MAX_CHANNELS
            for (ch in 0 until chCount) {
                var sz1 = z1[base + ch]
                var sz2 = z2[base + ch]
                var idx = ch
                while (idx < totalSamples) {
                    val x = interleaved[idx].toDouble()
                    val y = cb0 * x + sz1
                    sz1 = cb1 * x - ca1 * y + sz2
                    sz2 = cb2 * x - ca2 * y
                    interleaved[idx] = y.toFloat()
                    idx += chCount
                }
                if (abs(sz1) < 1e-20) sz1 = 0.0
                if (abs(sz2) < 1e-20) sz2 = 0.0
                z1[base + ch] = sz1
                z2[base + ch] = sz2
            }
        }
    }

    fun magnitudeDbAt(freqHz: Double): Double {
        val w = 2.0 * PI * freqHz / sampleRate.toDouble()
        val cw = cos(w)
        val sw = sin(w)
        val c2w = cos(2.0 * w)
        val s2w = sin(2.0 * w)
        var total = 0.0
        for (i in 0 until activeCount) {
            val nRe = b0[i] + b1[i] * cw + b2[i] * c2w
            val nIm = -(b1[i] * sw + b2[i] * s2w)
            val dRe = 1.0 + a1[i] * cw + a2[i] * c2w
            val dIm = -(a1[i] * sw + a2[i] * s2w)
            val m2 = (nRe * nRe + nIm * nIm) / (dRe * dRe + dIm * dIm + 1e-30)
            total += 10.0 * log10(m2.coerceAtLeast(1e-30))
        }
        return total
    }

    private fun recompute() {
        val fs = sampleRate.toDouble()
        val maxF = 0.48 * fs
        var count = 0
        for (spec in profile.filters) {
            if (count >= MAX_FILTERS) break
            if (!spec.enabled) continue
            val isShelfOrPeak = spec.type == PeqFilterType.PEAKING ||
                spec.type == PeqFilterType.LOW_SHELF ||
                spec.type == PeqFilterType.HIGH_SHELF
            if (isShelfOrPeak && abs(spec.gainDb) < 0.005) continue

            val f = spec.freqHz.coerceIn(1.0, maxF)
            val q = spec.q.coerceIn(0.05, 30.0)
            val gain = spec.gainDb.coerceIn(-MAX_GAIN_DB, MAX_GAIN_DB)
            val w0 = 2.0 * PI * f / fs
            val cw = cos(w0)
            val sw = sin(w0)
            val alpha = sw / (2.0 * q)
            val a = 10.0.pow(gain / 40.0)

            val rb0: Double
            val rb1: Double
            val rb2: Double
            val ra0: Double
            val ra1: Double
            val ra2: Double
            when (spec.type) {
                PeqFilterType.PEAKING -> {
                    rb0 = 1.0 + alpha * a
                    rb1 = -2.0 * cw
                    rb2 = 1.0 - alpha * a
                    ra0 = 1.0 + alpha / a
                    ra1 = -2.0 * cw
                    ra2 = 1.0 - alpha / a
                }
                PeqFilterType.LOW_SHELF -> {
                    val s = 2.0 * sqrt(a) * alpha
                    rb0 = a * ((a + 1.0) - (a - 1.0) * cw + s)
                    rb1 = 2.0 * a * ((a - 1.0) - (a + 1.0) * cw)
                    rb2 = a * ((a + 1.0) - (a - 1.0) * cw - s)
                    ra0 = (a + 1.0) + (a - 1.0) * cw + s
                    ra1 = -2.0 * ((a - 1.0) + (a + 1.0) * cw)
                    ra2 = (a + 1.0) + (a - 1.0) * cw - s
                }
                PeqFilterType.HIGH_SHELF -> {
                    val s = 2.0 * sqrt(a) * alpha
                    rb0 = a * ((a + 1.0) + (a - 1.0) * cw + s)
                    rb1 = -2.0 * a * ((a - 1.0) + (a + 1.0) * cw)
                    rb2 = a * ((a + 1.0) + (a - 1.0) * cw - s)
                    ra0 = (a + 1.0) - (a - 1.0) * cw + s
                    ra1 = 2.0 * ((a - 1.0) - (a + 1.0) * cw)
                    ra2 = (a + 1.0) - (a - 1.0) * cw - s
                }
                PeqFilterType.LOW_PASS -> {
                    rb0 = (1.0 - cw) * 0.5
                    rb1 = 1.0 - cw
                    rb2 = (1.0 - cw) * 0.5
                    ra0 = 1.0 + alpha
                    ra1 = -2.0 * cw
                    ra2 = 1.0 - alpha
                }
                PeqFilterType.HIGH_PASS -> {
                    rb0 = (1.0 + cw) * 0.5
                    rb1 = -(1.0 + cw)
                    rb2 = (1.0 + cw) * 0.5
                    ra0 = 1.0 + alpha
                    ra1 = -2.0 * cw
                    ra2 = 1.0 - alpha
                }
            }
            val inv = 1.0 / ra0
            b0[count] = rb0 * inv
            b1[count] = rb1 * inv
            b2[count] = rb2 * inv
            a1[count] = ra1 * inv
            a2[count] = ra2 * inv
            count++
        }
        activeCount = count

        // 1/48-octave peak headroom evaluation
        var peakDb = 0.0
        if (activeCount > 0) {
            val fCap = min(20_000.0, 0.49 * fs)
            val step = 2.0.pow(1.0 / 48.0)
            var f = 20.0
            while (f <= fCap) {
                val db = magnitudeDbAt(f)
                if (db > peakDb) peakDb = db
                f *= step
            }
        }
        val clampedPreamp = profile.preampDb.coerceIn(-MAX_GAIN_DB, MAX_GAIN_DB)
        appliedPreampDb = min(clampedPreamp, -peakDb)
        preGain = 10.0.pow(appliedPreampDb / 20.0)
    }

    companion object {
        const val MAX_FILTERS = 20
        const val MAX_GAIN_DB = 30.0
        private const val MAX_CHANNELS = 8
        private const val DEFAULT_Q = 0.7071067811865476

        private val PREAMP_REGEX = Regex("""^Preamp:\s*([+-]?\d+(?:\.\d+)?)\s*dB""", RegexOption.IGNORE_CASE)
        private val FILTER_REGEX = Regex(
            """^Filter(?:\s+\d+)?:\s*(ON|OFF)\s+([A-Za-z]+)\s+Fc\s+(\d+(?:\.\d+)?)\s*Hz(.*)$""",
            RegexOption.IGNORE_CASE,
        )
        private val GAIN_REGEX = Regex("""Gain\s+([+-]?\d+(?:\.\d+)?)\s*dB""", RegexOption.IGNORE_CASE)
        private val Q_REGEX = Regex("""\bQ\s+(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
        private val BW_REGEX = Regex("""\bBW\s+Oct\s+(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)

        /**
         * Parses Equalizer APO / AutoEq ParametricEQ.txt format.
         */
        fun parseApoText(text: String, name: String = "", source: String = ""): PeqParseResult {
            val clean = text.removePrefix("\uFEFF")
            var preamp = 0.0
            var channelStereo = true
            var skippedGraphic = false
            var skippedChan = 0
            val filters = mutableListOf<PeqFilterSpec>()

            for (rawLine in clean.lineSequence()) {
                val line = rawLine.substringBefore('#').trim()
                if (line.isEmpty()) continue
                if (line.startsWith("GraphicEQ:", ignoreCase = true)) {
                    skippedGraphic = true
                    continue
                }
                if (line.startsWith("Channel:", ignoreCase = true)) {
                    val tokens = line.substringAfter(':').trim().split(Regex("\\s+")).map { it.uppercase(Locale.ROOT) }.toSet()
                    channelStereo = "ALL" in tokens || (("L" in tokens || "1" in tokens) && ("R" in tokens || "2" in tokens))
                    continue
                }
                PREAMP_REGEX.find(line)?.let { m ->
                    preamp += m.groupValues[1].toDoubleOrNull() ?: 0.0
                    continue
                }
                FILTER_REGEX.find(line)?.let { m ->
                    if (!channelStereo) {
                        skippedChan++
                        continue
                    }
                    if (filters.size >= MAX_FILTERS) continue
                    val on = m.groupValues[1].equals("ON", ignoreCase = true)
                    val type = when (m.groupValues[2].uppercase(Locale.ROOT)) {
                        "PK", "PEQ", "MODAL", "PEAKING" -> PeqFilterType.PEAKING
                        "LS", "LSC", "LOWSHELF" -> PeqFilterType.LOW_SHELF
                        "HS", "HSC", "HIGHSHELF" -> PeqFilterType.HIGH_SHELF
                        "LP", "LPQ", "LOWPASS" -> PeqFilterType.LOW_PASS
                        "HP", "HPQ", "HIGHPASS" -> PeqFilterType.HIGH_PASS
                        else -> continue
                    }
                    val freq = m.groupValues[3].toDoubleOrNull()?.takeIf { it in 10.0..40_000.0 } ?: continue
                    val tail = m.groupValues[4]
                    val gain = GAIN_REGEX.find(tail)?.groupValues?.get(1)?.toDoubleOrNull()?.coerceIn(-MAX_GAIN_DB, MAX_GAIN_DB) ?: 0.0
                    val q = Q_REGEX.find(tail)?.groupValues?.get(1)?.toDoubleOrNull()
                        ?: BW_REGEX.find(tail)?.groupValues?.get(1)?.toDoubleOrNull()?.let { bw ->
                            val twoBw = 2.0.pow(bw)
                            sqrt(twoBw) / (twoBw - 1.0)
                        }
                        ?: DEFAULT_Q
                    filters.add(
                        PeqFilterSpec(
                            enabled = on,
                            type = type,
                            freqHz = freq,
                            gainDb = gain,
                            q = q.coerceIn(0.05, 30.0),
                        ),
                    )
                }
            }

            return PeqParseResult(
                profile = PeqProfile(
                    name = name,
                    source = source,
                    preampDb = preamp.coerceIn(-MAX_GAIN_DB, MAX_GAIN_DB),
                    filters = filters,
                ),
                skippedGraphicEq = skippedGraphic,
                skippedChannelFilters = skippedChan,
            )
        }

        fun formatApoText(profile: PeqProfile): String = buildString {
            append("Preamp: ").append(String.format(Locale.US, "%.1f dB\n", profile.preampDb))
            profile.filters.forEachIndexed { idx, f ->
                val state = if (f.enabled) "ON" else "OFF"
                val code = when (f.type) {
                    PeqFilterType.PEAKING -> "PK"
                    PeqFilterType.LOW_SHELF -> "LSC"
                    PeqFilterType.HIGH_SHELF -> "HSC"
                    PeqFilterType.LOW_PASS -> "LPQ"
                    PeqFilterType.HIGH_PASS -> "HPQ"
                }
                append("Filter ${idx + 1}: $state $code Fc ${String.format(Locale.US, "%.1f", f.freqHz)} Hz")
                if (f.type != PeqFilterType.LOW_PASS && f.type != PeqFilterType.HIGH_PASS) {
                    append(" Gain ${String.format(Locale.US, "%.1f", f.gainDb)} dB")
                }
                append(" Q ${String.format(Locale.US, "%.2f", f.q)}\n")
            }
        }
    }
}
