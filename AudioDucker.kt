package com.voicebridge

import android.content.Context
import android.media.AudioManager

/** Приглушает звук звонка (голос собеседника), пока говорит ИИ-переводчик. */
class AudioDucker(ctx: Context, private val duckFactor: Float = 0.25f) {
    private val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val streams = intArrayOf(AudioManager.STREAM_VOICE_CALL, AudioManager.STREAM_MUSIC)
    private val saved = HashMap<Int, Int>()
    private var ducked = false

    fun duck() {
        if (ducked) return
        ducked = true
        for (s in streams) {
            val v = am.getStreamVolume(s)
            saved[s] = v
            // MUSIC не трогаем: там играет сам ИИ-голос
            if (s == AudioManager.STREAM_VOICE_CALL)
                am.setStreamVolume(s, maxOf(1, (v * duckFactor).toInt()), 0)
        }
    }

    fun restore() {
        if (!ducked) return
        ducked = false
        saved[AudioManager.STREAM_VOICE_CALL]?.let {
            am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, it, 0)
        }
    }
}
