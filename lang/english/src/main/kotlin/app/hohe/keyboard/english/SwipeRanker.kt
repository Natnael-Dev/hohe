package app.hohe.keyboard.english

import app.hohe.keyboard.core.engine.SwipeTrace
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Turns a swipe into words. The finger path is read as letters (every key its straight segments
 * pass near, so fast swipes lose nothing), the dictionary supplies words those letters can spell,
 * and each word is scored by how closely its key path matches the finger path, plus word frequency.
 * All geometry is in key widths, so the result does not depend on screen size.
 */
internal object SwipeRanker {
    /** Points each path is resampled to before comparing shapes. */
    const val SAMPLES = 24

    /** How far from a key centre (in key widths) a path point still counts as touching that key. */
    const val KEY_REACH = 0.6f

    /** Score weight of ln(frequency): a word seen twice as often gains about 0.17 key widths. */
    const val FREQUENCY_WEIGHT = 0.25f

    /** Letters the finger crossed, in order, sampled along the path so no key is skipped. */
    fun letters(trace: SwipeTrace): String {
        if (trace.size < 2 || trace.keyWidth <= 0f || trace.centers.isEmpty()) return ""
        val unit = trace.keyWidth
        val step = unit / 4f
        val out = StringBuilder()

        fun touch(
            x: Float,
            y: Float,
        ) {
            var best: Char? = null
            var bestDist = Float.MAX_VALUE
            for ((c, centre) in trace.centers) {
                val d = hypot(x - centre.first, y - centre.second) / unit
                if (d < bestDist) {
                    bestDist = d
                    best = c
                }
            }
            if (best != null && bestDist <= KEY_REACH && (out.isEmpty() || out.last() != best)) out.append(best)
        }
        touch(trace.xs[0], trace.ys[0])
        for (i in 0 until trace.size - 1) {
            val x0 = trace.xs[i]
            val y0 = trace.ys[i]
            val len = hypot(trace.xs[i + 1] - x0, trace.ys[i + 1] - y0)
            val n = max(1, kotlin.math.ceil(len / step).toInt())
            for (s in 1..n) {
                val t = s.toFloat() / n
                touch(x0 + (trace.xs[i + 1] - x0) * t, y0 + (trace.ys[i + 1] - y0) * t)
            }
        }
        return out.toString()
    }

    /**
     * Ranks [words] (already spelt from the path's letters) by shape fit and frequency and keeps
     * the best [max]. Words with a letter missing from the keyboard are dropped.
     */
    fun rank(
        trace: SwipeTrace,
        words: List<String>,
        frequency: (String) -> Int,
        max: Int,
    ): List<String> {
        if (trace.size < 2 || trace.keyWidth <= 0f) return emptyList()
        val unit = trace.keyWidth
        val user =
            resample(
                List(trace.size) { (trace.xs[it] / unit) to (trace.ys[it] / unit) },
            )
        return words
            .mapNotNull { word ->
                val ideal =
                    word.map { c ->
                        val centre = trace.centers[c] ?: return@mapNotNull null
                        (centre.first / unit) to (centre.second / unit)
                    }
                if (ideal.size != word.length) return@mapNotNull null
                val shape = resample(ideal)
                var sum = 0f
                for (i in 0 until SAMPLES) {
                    sum += hypot(user[i].first - shape[i].first, user[i].second - shape[i].second)
                }
                val score = -(sum / SAMPLES) + FREQUENCY_WEIGHT * ln(frequency(word).toFloat() + 1f)
                word to score
            }.sortedByDescending { it.second }
            .map { it.first }
            .distinct()
            .take(max)
    }

    /** [points] resampled to [SAMPLES] points evenly spaced along the polyline. */
    internal fun resample(points: List<Pair<Float, Float>>): List<Pair<Float, Float>> {
        if (points.isEmpty()) return List(SAMPLES) { 0f to 0f }
        val cum = FloatArray(points.size)
        for (i in 1 until points.size) {
            val (ax, ay) = points[i - 1]
            val (bx, by) = points[i]
            cum[i] = cum[i - 1] + sqrt((bx - ax) * (bx - ax) + (by - ay) * (by - ay))
        }
        val total = cum.last()
        if (total <= 0f) return List(SAMPLES) { points[0] }
        val out = ArrayList<Pair<Float, Float>>(SAMPLES)
        var seg = 0
        for (k in 0 until SAMPLES) {
            val target = total * k / (SAMPLES - 1)
            while (seg < points.size - 2 && cum[seg + 1] < target) seg++
            val span = cum[seg + 1] - cum[seg]
            val t = if (span <= 0f) 0f else min(1f, max(0f, (target - cum[seg]) / span))
            val (ax, ay) = points[seg]
            val (bx, by) = points[seg + 1]
            out += (ax + (bx - ax) * t) to (ay + (by - ay) * t)
        }
        return out
    }
}
