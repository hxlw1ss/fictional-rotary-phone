package com.voicebridge

import android.app.*
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.media.*
import android.media.audiofx.AcousticEchoCanceler
import android.os.IBinder
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.TextView
import androidx.core.app.NotificationCompat
import java.util.concurrent.Executors

class TranslatorService : Service() {
    private val rate = 24000
    private lateinit var wm: WindowManager
    private var overlay: TextView? = null
    private var client: RealtimeClient? = null
    private var recorder: AudioRecord? = null
    private var track: AudioTrack? = null
    private lateinit var ducker: AudioDucker
    private val playExec = Executors.newSingleThreadExecutor()
    @Volatile private var running = false
    @Volatile private var paused = false
    @Volatile private var playEndMs = 0L

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP") { stopSelf(); return START_NOT_STICKY }
        val key = intent?.getStringExtra("key") ?: return START_NOT_STICKY
        startForeground(1, notification())
        if (running) return START_NOT_STICKY
        running = true
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        ducker = AudioDucker(this)
        showOverlay()
        startPlayback()
        client = RealtimeClient(key, ::onTranslatedAudio) { status(it) }.also { it.connect() }
        startRecording()
        return START_NOT_STICKY
    }

    // ---------- Воспроизведение ИИ-голоса ----------
    private fun startPlayback() {
        val buf = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT) * 4
        track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(buf).build().also { it.setVolume(1f); it.play() }
    }

    private fun onTranslatedAudio(pcm: ByteArray) {
        val now = System.currentTimeMillis()
        playEndMs = maxOf(playEndMs, now) + pcm.size / 48   // 24кГц*2 байта = 48 байт/мс
        playExec.execute { track?.write(pcm, 0, pcm.size) }
    }

    // ---------- Запись микрофона + приглушение ----------
    private fun startRecording() {
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 4800))
        if (AcousticEchoCanceler.isAvailable())
            AcousticEchoCanceler.create(rec.audioSessionId)?.enabled = true
        recorder = rec
        rec.startRecording()
        Thread {
            val buf = ByteArray(4800) // 100 мс
            while (running) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) continue
                val speaking = System.currentTimeMillis() < playEndMs + 300
                if (speaking) ducker.duck() else ducker.restore()
                // пока ИИ говорит или стоит пауза, микрофон не отправляем (защита от эха/петли)
                if (!speaking && !paused) client?.sendAudio(buf, n)
            }
        }.start()
    }

    // ---------- Плавающая кнопка ----------
    private fun showOverlay() {
        val size = (64 * resources.displayMetrics.density).toInt()
        val tv = TextView(this).apply {
            text = "🌐"; textSize = 26f; gravity = Gravity.CENTER
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.parseColor("#2E7D32")) }
        }
        val lp = WindowManager.LayoutParams(size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.START; x = 20; y = 300
        }
        var sx = 0; var sy = 0; var tx = 0f; var ty = 0f; var moved = false
        tv.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { sx = lp.x; sy = lp.y; tx = e.rawX; ty = e.rawY; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (e.rawX - tx).toInt(); val dy = (e.rawY - ty).toInt()
                    if (Math.abs(dx) + Math.abs(dy) > 10) moved = true
                    lp.x = sx + dx; lp.y = sy + dy; wm.updateViewLayout(tv, lp)
                }
                MotionEvent.ACTION_UP -> if (!moved) {
                    if (e.eventTime - e.downTime > 800) stopSelf() else togglePause(tv)
                }
            }
            true
        }
        wm.addView(tv, lp); overlay = tv
    }

    private fun togglePause(tv: TextView) {
        paused = !paused
        (tv.background as GradientDrawable).setColor(Color.parseColor(if (paused) "#757575" else "#2E7D32"))
        tv.text = if (paused) "⏸" else "🌐"
    }

    private fun status(s: String) {
        overlay?.post { android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show() }
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("vb", "VoiceBridge", NotificationManager.IMPORTANCE_LOW))
        return NotificationCompat.Builder(this, "vb")
            .setContentTitle("VoiceBridge работает")
            .setContentText("Живой перевод RU ⇄ ES")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .addAction(0, "ВЫКЛЮЧИТЬ", PendingIntent.getService(this, 0,
                Intent(this, TranslatorService::class.java).setAction("STOP"), PendingIntent.FLAG_IMMUTABLE))
            .build()
    }

    override fun onDestroy() {
        running = false
        ducker.restore()
        client?.close()
        recorder?.run { stop(); release() }
        track?.run { stop(); release() }
        overlay?.let { wm.removeView(it) }
        playExec.shutdown()
        super.onDestroy()
    }
}
