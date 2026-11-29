package com.voicebridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.Build
import android.os.IBinder
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import java.util.concurrent.Executors

class TranslatorService : Service() {
    private val rate = 24000
    private var wm: WindowManager? = null
    private var overlay: TextView? = null
    private var client: RealtimeClient? = null
    private var recorder: AudioRecord? = null
    private var track: AudioTrack? = null
    private var ducker: AudioDucker? = null
    private val playExec = Executors.newSingleThreadExecutor()
    @Volatile private var running = false
    @Volatile private var paused = false
    @Volatile private var playEndMs = 0L

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP") { stopSelf(); return START_NOT_STICKY }
        val key = intent?.getStringExtra("key")
        if (key == null) { stopSelf(); return START_NOT_STICKY }
        showForeground()
        if (running) return START_NOT_STICKY
        running = true

        val my = intent.getStringExtra("my") ?: "Русский"
        val their = intent.getStringExtra("their") ?: "Испанский"
        val voice = intent.getStringExtra("voice") ?: "marin"
        val duck = intent.getIntExtra("duck", 25)

        val instructions = "You are a live voice interpreter between $my and $their. " +
            "When you hear $their, say it in natural $my. When you hear $my, say it in natural $their. " +
            "Translate meaning and tone, not word by word. Never answer questions, never add comments, " +
            "never explain. If the speech is unclear, stay silent."

        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        ducker = AudioDucker(this, duck / 100f)
        showOverlay()
        startPlayback()
        client = RealtimeClient(key, voice, instructions, { onTranslatedAudio(it) }, { status(it) })
        client?.connect()
        startRecording()
        return START_NOT_STICKY
    }

    private fun showForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("vb", "VoiceBridge", NotificationManager.IMPORTANCE_LOW))
        val stopIntent = PendingIntent.getService(this, 0,
            Intent(this, TranslatorService::class.java).setAction("STOP"), PendingIntent.FLAG_IMMUTABLE)
        val n: Notification = NotificationCompat.Builder(this, "vb")
            .setContentTitle("VoiceBridge работает")
            .setContentText("Живой перевод. Нажми, чтобы выключить")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(stopIntent)
            .addAction(0, "ВЫКЛЮЧИТЬ", stopIntent)
            .build()
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        ServiceCompat.startForeground(this, 1, n, type)
    }

    // ---------- Воспроизведение ИИ-голоса ----------
    private fun startPlayback() {
        val min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val format = AudioFormat.Builder()
            .setSampleRate(rate)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        val t = AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(format)
            .setBufferSizeInBytes(min * 4)
            .build()
        t.play()
        track = t
    }

    private fun onTranslatedAudio(pcm: ByteArray) {
        val now = System.currentTimeMillis()
        playEndMs = maxOf(playEndMs, now) + pcm.size / 48   // 24кГц * 2 байта = 48 байт/мс
        playExec.execute { track?.write(pcm, 0, pcm.size) }
    }

    // ---------- Запись микрофона + приглушение ----------
    private fun startRecording() {
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 4800))
        if (AcousticEchoCanceler.isAvailable()) {
            AcousticEchoCanceler.create(rec.audioSessionId)?.enabled = true
        }
        recorder = rec
        rec.startRecording()
        Thread {
            val buf = ByteArray(4800) // 100 мс
            while (running) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) continue
                val speaking = System.currentTimeMillis() < playEndMs + 300
                if (speaking) ducker?.duck() else ducker?.restore()
                // пока ИИ говорит или стоит пауза, микрофон не отправляем (защита от эха)
                if (!speaking && !paused) client?.sendAudio(buf, n)
            }
        }.start()
    }

    // ---------- Плавающая кнопка ----------
    private fun showOverlay() {
        val manager = wm ?: return
        val size = (64 * resources.displayMetrics.density).toInt()
        val tv = TextView(this)
        tv.text = "🌐"
        tv.textSize = 26f
        tv.gravity = Gravity.CENTER
        val bg = GradientDrawable()
        bg.shape = GradientDrawable.OVAL
        bg.setColor(Color.parseColor("#2E7D32"))
        tv.background = bg

        val lp = WindowManager.LayoutParams(size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT)
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = 20
        lp.y = 300

        var sx = 0; var sy = 0; var tx = 0f; var ty = 0f; var moved = false
        tv.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { sx = lp.x; sy = lp.y; tx = e.rawX; ty = e.rawY; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (e.rawX - tx).toInt()
                    val dy = (e.rawY - ty).toInt()
                    if (Math.abs(dx) + Math.abs(dy) > 10) moved = true
                    lp.x = sx + dx
                    lp.y = sy + dy
                    manager.updateViewLayout(tv, lp)
                }
                MotionEvent.ACTION_UP -> if (!moved) {
                    if (e.eventTime - e.downTime > 800) stopSelf() else togglePause(tv)
                }
            }
            true
        }
        manager.addView(tv, lp)
        overlay = tv
    }

    private fun togglePause(tv: TextView) {
        paused = !paused
        (tv.background as GradientDrawable).setColor(Color.parseColor(if (paused) "#757575" else "#2E7D32"))
        tv.text = if (paused) "⏸" else "🌐"
    }

    private fun status(s: String) {
        overlay?.post { Toast.makeText(this, s, Toast.LENGTH_SHORT).show() }
    }

    override fun onDestroy() {
        running = false
        ducker?.restore()
        client?.close()
        try { recorder?.stop() } catch (_: Exception) {}
        recorder?.release()
        try { track?.stop() } catch (_: Exception) {}
        track?.release()
        overlay?.let { try { wm?.removeView(it) } catch (_: Exception) {} }
        playExec.shutdown()
        super.onDestroy()
    }
}
