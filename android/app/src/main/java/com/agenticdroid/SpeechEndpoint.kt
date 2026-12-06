package com.agenticdroid

/** One microphone turn. Times are elapsed milliseconds since recording started. */
internal class SpeechEndpoint {
    private val initial = ArrayList<Pair<Long, Int>>(6)
    private var noise = 0.0
    private var previousAbove = false
    private var lastSpeech: Long? = null
    private var recentPeak = 0.0
    private var previousPeak = 0
    private val tail = ArrayDeque<Int>(5)
    val heardSpeech: Boolean get() = lastSpeech != null

    fun hasRecentSpeech(elapsed: Long): Boolean = lastSpeech?.let { elapsed - it <= 120 } == true

    fun shouldStop(elapsed: Long, peak: Int): Boolean {
        if (initial.isEmpty() && peak == 0) return elapsed >= 6_500
        if (!heardSpeech) {
            // Calibrate from local contrast, including when speech starts on the first
            // frame. Replaying the window retains the syllable before its first pause.
            if (initial.size == 6) initial.removeAt(0)
            initial.add(elapsed to peak)
            if (initial.size == 6) {
                val levels = initial.map { it.second }.sorted()
                noise = levels[1].toDouble()
                previousAbove = false
                initial.forEach { (time, level) -> sample(time, level) }
            }
        } else {
            // A louder background can appear while the user is talking. A steady,
            // quieter tail gives us another noise estimate once the voice falls away.
            if (previousAbove && peak < previousPeak * 0.45) {
                tail.clear()
                tail.addLast(peak)
            } else if (tail.isNotEmpty()) {
                tail.addLast(peak)
            }
            if (tail.size == 5) {
                val low = tail.min()
                val high = tail.max()
                if (high < recentPeak * 0.45 && high <= low * 1.35) noise = low.toDouble()
                tail.clear()
            }
            sample(elapsed, peak)
        }
        val turnEnded = lastSpeech?.let { elapsed - it >= 560 } ?: (elapsed >= 6_500)
        return elapsed >= 25_000 || turnEnded
    }

    private fun sample(elapsed: Long, peak: Int) {
        val threshold = maxOf(140.0, noise * 1.75, recentPeak * 0.09)
        val above = peak > threshold
        if (above && previousAbove) {
            lastSpeech = elapsed
            recentPeak = maxOf(peak.toDouble(), recentPeak * 0.95)
        } else if (!above) {
            val rate = if (peak < noise) 0.28 else 0.05
            noise += (peak - noise) * rate
            recentPeak *= 0.97
        }
        previousAbove = above
        previousPeak = peak
    }
}
