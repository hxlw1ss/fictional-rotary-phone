package com.voicebridge

/** Оценка высоты голоса (F0, Гц) по куску речи: ниже ~165 Гц = мужской, выше = женский. */
object PitchDetector {
    fun medianF0(pcm: ShortArray, rate: Int): Float {
        val frame = 800          // 50 мс при 16 кГц
        val hop = 400
        val minLag = rate / 400  // до 400 Гц
        val maxLag = rate / 70   // от 70 Гц
        val values = ArrayList<Float>()
        val x = FloatArray(frame)
        var start = 0
        while (start + frame <= pcm.size) {
            var e0 = 0f
            for (i in 0 until frame) {
                val v = pcm[start + i].toFloat()
                x[i] = v
                e0 += v * v
            }
            val rms = Math.sqrt((e0 / frame).toDouble()).toFloat()
            if (rms > 250f) {
                var bestLag = 0
                var best = 0f
                for (lag in minLag..maxLag) {
                    var r = 0f
                    for (i in 0 until frame - lag) r += x[i] * x[i + lag]
                    val norm = r / e0
                    if (norm > best) { best = norm; bestLag = lag }
                }
                if (best > 0.45f && bestLag > 0) values.add(rate.toFloat() / bestLag)
            }
            start += hop
        }
        if (values.size < 3) return 0f
        values.sort()
        return values[values.size / 2]
    }
}
