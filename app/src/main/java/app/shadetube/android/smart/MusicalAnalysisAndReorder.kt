package app.shadetube.android.smart

import app.shadetube.android.audio.AutoMixPlanner
import app.shadetube.android.audio.Radix2Fft
import app.shadetube.android.db.BpmKeyDao
import app.shadetube.android.db.BpmKeyEntity
import app.shadetube.android.model.Track
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

enum class SmartReorderArc { FLOW, WARMUP, PEAK, COOLDOWN }

data class MusicalFeatures(
    val trackId: String,
    val bpm: Double = 0.0,
    val keyIndex: Int = -1, // 0..11 Major (C..B), 12..23 Minor (Cm..Bm)
    val energy: Double = 0.5, // 0..1
) {
    val camelotCode: String get() = CamelotWheel.toCamelot(keyIndex)
    val keyLabel: String get() = CamelotWheel.toKeyName(keyIndex)
}

data class PlaylistMoveOp(
    val fromIndex: Int,
    val toIndex: Int,
    val trackId: String,
)

/**
 * Camelot Wheel (1A..12B) + Harmonic Distance + Krumhansl-Schmuckler Key Detector + Energy Estimator
 * + Smart Reorder (Harmonic + BPM + Energy Arc optimizer with LIS minimal Spotify playlist moves).
 */
object CamelotWheel {
    private val KEY_NAMES = arrayOf(
        "C", "C#", "D", "Eb", "E", "F", "F#", "G", "Ab", "A", "Bb", "B",
        "Cm", "C#m", "Dm", "Ebm", "Em", "Fm", "F#m", "Gm", "Abm", "Am", "Bbm", "Bm",
    )

    // Mapping 0..11 Major -> Camelot B numbers, 12..23 Minor -> Camelot A numbers
    private val MAJOR_NUM = intArrayOf(8, 3, 10, 5, 12, 7, 2, 9, 4, 11, 6, 1)
    private val MINOR_NUM = intArrayOf(5, 12, 7, 2, 9, 4, 11, 6, 1, 8, 3, 10)

    fun toKeyName(keyIndex: Int): String = if (keyIndex in KEY_NAMES.indices) KEY_NAMES[keyIndex] else ""

    fun toCamelot(keyIndex: Int): String = when (keyIndex) {
        in 0..11 -> "${MAJOR_NUM[keyIndex]}B"
        in 12..23 -> "${MINOR_NUM[keyIndex - 12]}A"
        else -> ""
    }

    fun parseKeyName(raw: String): Int {
        val s = raw.trim().replace("♯", "#").replace("♭", "b")
        // Also support Camelot notation like "8A", "11B"
        val cam = Regex("""^(\d{1,2})([ABab])$""").matchEntire(s)
        if (cam != null) {
            val num = cam.groupValues[1].toIntOrNull() ?: return -1
            val isMinor = cam.groupValues[2].equals("A", ignoreCase = true)
            val arr = if (isMinor) MINOR_NUM else MAJOR_NUM
            val idx = arr.indexOf(num)
            return if (idx >= 0) (if (isMinor) idx + 12 else idx) else -1
        }
        val idx = KEY_NAMES.indexOfFirst { it.equals(s, ignoreCase = true) }
        return idx
    }

    /**
     * Returns harmonic transition cost in [0.0..1.0]:
     * 0.0 = exact same key, 0.1 = ±1 step on wheel or relative major/minor (e.g. 8A <-> 8B),
     * 0.35 = ±2 steps, 0.8..1.0 = clashing keys.
     */
    fun harmonicDistance(k1: Int, k2: Int): Double {
        if (k1 !in 0..23 || k2 !in 0..23) return 0.35
        if (k1 == k2) return 0.0
        val n1 = if (k1 < 12) MAJOR_NUM[k1] else MINOR_NUM[k1 - 12]
        val n2 = if (k2 < 12) MAJOR_NUM[k2] else MINOR_NUM[k2 - 12]
        val modeDiff = (k1 < 12) != (k2 < 12)
        val rawDiff = abs(n1 - n2)
        val wheelDist = min(rawDiff, 12 - rawDiff)
        return when {
            wheelDist == 0 && modeDiff -> 0.10 // relative major/minor (8A <-> 8B)
            wheelDist == 1 && !modeDiff -> 0.12 // adjacent on wheel (8A -> 9A)
            wheelDist == 1 && modeDiff -> 0.28
            wheelDist == 2 && !modeDiff -> 0.38
            else -> (0.45 + wheelDist * 0.09).coerceAtMost(1.0)
        }
    }
}

object MusicalAnalyzer {
    // Krumhansl-Schmuckler tonal key profiles
    private val MAJOR_PROFILE = doubleArrayOf(6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88)
    private val MINOR_PROFILE = doubleArrayOf(6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17)

    fun analyzeMonoPcm(trackId: String, mono: FloatArray, sampleRate: Int = 11_025): MusicalFeatures {
        val grid = AutoMixPlanner.estimateBeatGrid(mono, sampleRate)
        val key = detectKey(mono, sampleRate)
        val energy = estimateEnergy(mono)
        return MusicalFeatures(trackId = trackId, bpm = grid.bpm, keyIndex = key, energy = energy)
    }

    fun detectKey(mono: FloatArray, sampleRate: Int = 11_025): Int {
        val nFft = 2048
        val hop = 1024
        val frames = ((mono.size - nFft) / hop).coerceAtMost(300)
        if (frames < 4) return -1

        val hann = DoubleArray(nFft) { i -> 0.5 * (1.0 - cos(2.0 * PI * i / nFft)) }
        val re = DoubleArray(nFft)
        val im = DoubleArray(nFft)
        val chroma = DoubleArray(12)

        for (fr in 0 until frames) {
            val base = fr * hop
            for (i in 0 until nFft) {
                re[i] = mono[base + i].toDouble() * hann[i]
                im[i] = 0.0
            }
            Radix2Fft.fft(re, im)
            for (k in 4 until nFft / 2) {
                val freq = k.toDouble() * sampleRate / nFft
                if (freq !in 65.0..2200.0) continue
                val mag = sqrt(re[k] * re[k] + im[k] * im[k])
                val midi = 69.0 + 12.0 * log2(freq / 440.0)
                val pc = ((midi.roundToInt() % 12) + 12) % 12
                chroma[pc] += mag
            }
        }
        val chromaMean = chroma.average()
        if (chromaMean < 1e-6) return -1

        var bestKey = -1
        var bestCorr = -2.0
        for (tonic in 0 until 12) {
            val cMaj = pearson(chroma, MAJOR_PROFILE, tonic)
            if (cMaj > bestCorr) {
                bestCorr = cMaj
                bestKey = tonic
            }
            val cMin = pearson(chroma, MINOR_PROFILE, tonic)
            if (cMin > bestCorr) {
                bestCorr = cMin
                bestKey = tonic + 12
            }
        }
        return bestKey
    }

    fun estimateEnergy(mono: FloatArray): Double {
        if (mono.isEmpty()) return 0.5
        var sumSq = 0.0
        for (x in mono) sumSq += x * x
        val rms = sqrt(sumSq / mono.size)
        return (ln(1.0 + rms * 18.0) / ln(19.0)).coerceIn(0.0, 1.0)
    }

    private fun pearson(chroma: DoubleArray, profile: DoubleArray, shift: Int): Double {
        val mX = chroma.average()
        val mY = profile.average()
        var num = 0.0
        var dx2 = 0.0
        var dy2 = 0.0
        for (i in 0 until 12) {
            val x = chroma[(i + shift) % 12] - mX
            val y = profile[i] - mY
            num += x * y
            dx2 += x * x
            dy2 += y * y
        }
        val denom = sqrt(dx2 * dy2)
        return if (denom > 1e-12) num / denom else 0.0
    }
}

object SmartReorderEngine {

    /**
     * Reorders [tracks] using Camelot harmonic distance, BPM tempo continuity (incl. half/double time),
     * and the chosen Energy Arc via greedy nearest-neighbor + 2-opt local refinement.
     */
    fun reorder(
        tracks: List<Track>,
        featuresById: Map<String, MusicalFeatures>,
        arc: SmartReorderArc = SmartReorderArc.FLOW,
    ): List<Track> {
        if (tracks.size <= 2) return tracks
        val feats = tracks.map { t -> featuresById[t.id] ?: MusicalFeatures(t.id) }

        fun bpmCost(a: Double, b: Double): Double {
            if (a !in 50.0..220.0 || b !in 50.0..220.0) return 0.25
            val d1 = abs(a - b) / maxOf(a, b)
            val d2 = abs(a * 2.0 - b) / maxOf(a * 2.0, b)
            val d3 = abs(a - b * 2.0) / maxOf(a, b * 2.0)
            return minOf(d1, d2, d3).coerceIn(0.0, 1.0)
        }

        fun pairCost(i: Int, j: Int): Double {
            val fa = feats[i]
            val fb = feats[j]
            val h = CamelotWheel.harmonicDistance(fa.keyIndex, fb.keyIndex)
            val b = bpmCost(fa.bpm, fb.bpm)
            val eDiff = abs(fa.energy - fb.energy)
            return h * 0.45 + b * 0.40 + eDiff * 0.15
        }

        // Choose starting index based on energy arc
        val startIdx = when (arc) {
            SmartReorderArc.WARMUP -> feats.indices.minByOrNull { feats[it].energy } ?: 0
            SmartReorderArc.COOLDOWN -> feats.indices.maxByOrNull { feats[it].energy } ?: 0
            SmartReorderArc.PEAK -> feats.indices.minByOrNull { abs(feats[it].energy - 0.35) } ?: 0
            SmartReorderArc.FLOW -> 0
        }

        val used = BooleanArray(tracks.size)
        val order = IntArray(tracks.size)
        order[0] = startIdx
        used[startIdx] = true

        for (step in 1 until tracks.size) {
            val prev = order[step - 1]
            val progress = step.toDouble() / (tracks.size - 1).coerceAtLeast(1)
            val targetEnergy = when (arc) {
                SmartReorderArc.WARMUP -> 0.2 + 0.75 * progress
                SmartReorderArc.COOLDOWN -> 0.9 - 0.7 * progress
                SmartReorderArc.PEAK -> 0.3 + 0.65 * kotlin.math.sin(progress * PI)
                SmartReorderArc.FLOW -> feats[prev].energy
            }
            var bestNext = -1
            var bestScore = Double.MAX_VALUE
            for (cand in tracks.indices) {
                if (used[cand]) continue
                val sc = pairCost(prev, cand) + abs(feats[cand].energy - targetEnergy) * 0.30
                if (sc < bestScore) {
                    bestScore = sc
                    bestNext = cand
                }
            }
            order[step] = bestNext
            used[bestNext] = true
        }

        // 2-opt refinement pass (keeps fixed start, lowers total transition cost)
        var improved = true
        var passes = 0
        while (improved && passes < 8) {
            improved = false
            passes++
            for (i in 1 until order.size - 2) {
                for (j in i + 1 until order.size - 1) {
                    val cur = pairCost(order[i - 1], order[i]) + pairCost(order[j], order[j + 1])
                    val swapped = pairCost(order[i - 1], order[j]) + pairCost(order[i], order[j + 1])
                    if (swapped + 1e-4 < cur) {
                        var l = i
                        var r = j
                        while (l < r) {
                            val tmp = order[l]; order[l] = order[r]; order[r] = tmp
                            l++; r--
                        }
                        improved = true
                    }
                }
            }
        }
        return order.map { tracks[it] }
    }

    /**
     * Computes the minimal sequence of single-item move operations transforming [currentIds] into [desiredIds]
     * using Longest Increasing Subsequence (LIS) to keep the largest already-ordered backbone stationary.
     */
    fun minimalMoveOps(currentIds: List<String>, desiredIds: List<String>): List<PlaylistMoveOp> {
        if (currentIds.size != desiredIds.size || currentIds == desiredIds) return emptyList()
        val desiredPos = desiredIds.withIndex().associate { (idx, id) -> id to idx }
        val mapped = currentIds.map { desiredPos[it] ?: return emptyList() }

        // Compute LIS indices in `mapped`
        val n = mapped.size
        val tails = IntArray(n)
        val tailIndices = IntArray(n)
        val prev = IntArray(n) { -1 }
        var len = 0
        for (i in 0 until n) {
            val x = mapped[i]
            var lo = 0
            var hi = len
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (tails[mid] < x) lo = mid + 1 else hi = mid
            }
            tails[lo] = x
            tailIndices[lo] = i
            if (lo > 0) prev[i] = tailIndices[lo - 1]
            if (lo == len) len++
        }
        val stationary = HashSet<String>()
        var k = if (len > 0) tailIndices[len - 1] else -1
        while (k >= 0) {
            stationary.add(currentIds[k])
            k = prev[k]
        }

        val working = currentIds.toMutableList()
        val ops = mutableListOf<PlaylistMoveOp>()
        for (targetIdx in desiredIds.indices) {
            val id = desiredIds[targetIdx]
            if (id in stationary) continue
            val fromIdx = working.indexOf(id)
            if (fromIdx < 0 || fromIdx == targetIdx) continue
            working.removeAt(fromIdx)
            val insertIdx = targetIdx.coerceIn(0, working.size)
            working.add(insertIdx, id)
            ops.add(PlaylistMoveOp(fromIndex = fromIdx, toIndex = insertIdx, trackId = id))
        }
        return ops
    }
}
