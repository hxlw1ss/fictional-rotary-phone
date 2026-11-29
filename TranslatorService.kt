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
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Бесплатный офлайн-конвейер на телефоне:
 * микрофон -> Vosk (распознавание, 2 языка сразу) -> ML Kit (перевод) -> TextToSpeech (голос).
 * Высота голоса говорящего определяется и переносится на голос озвучки (мужской/женский, ниже/выше).
 */
class TranslatorService : Service() {
    private val rate = 16000
    private var wm: WindowManager? = null
    private var button: TextView? = null
    private var caption: TextView? = null
    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    private var ducker: AudioDucker? = null
    private val ui = Handler(Looper.getMainLooper())
    private val capToken = Any()
    private val translators = HashMap<String, Translator>()
    private val pending = AtomicInteger(0)
    @Volatile private var running = false
    @Volatile private var paused = false
    @Volatile private var tailEnd = 0L
    private var myCode = "ru"
    private var theirCode = "es"
    private var baseFemale = true

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP") { stopSelf(); return START_NOT_STICKY }
        if (intent?.getStringExtra("my") == null) { stopSelf(); return START_NOT_STICKY }
        showForeground()
        if (running) return START_NOT_STICKY
        running = true
        myCode = intent.getStringExtra("my") ?: "ru"
        theirCode = intent.getStringExtra("their") ?: "es"
        baseFemale = intent.getBooleanExtra("female", true)
        ducker = AudioDucker(this, intent.getIntExtra("duck", 25) / 100f)
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        showOverlay()
        initTts()
        Thread { runPipeline() }.start()
        return START_NOT_STICKY
    }

    // ---------- Основной конвейер ----------
    private fun runPipeline() {
        var modelA: Model? = null
        var modelB: Model? = null
        try {
            status("Загружаю распознавание…")
            modelA = Model(ModelManager.dir(this, myCode).absolutePath)
            modelB = Model(ModelManager.dir(this, theirCode).absolutePath)
            val recA = Recognizer(modelA, rate.toFloat())
            val recB = Recognizer(modelB, rate.toFloat())
            recA.setWords(true)
            recB.setWords(true)
            prefetch(myCode, theirCode)
            prefetch(theirCode, myCode)
            status("Готово. Говорите!")
            loop(recA, recB)
            recA.close()
            recB.close()
        } catch (e: Throwable) {
            status("Ошибка: ${e.message}")
        } finally {
            try { modelA?.close() } catch (_: Throwable) {}
            try { modelB?.close() } catch (_: Throwable) {}
        }
    }

    private fun loop(recA: Recognizer, recB: Recognizer) {
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 8000))
        if (AcousticEchoCanceler.isAvailable()) {
            AcousticEchoCanceler.create(rec.audioSessionId)?.enabled = true
        }
        rec.startRecording()
        val buf = ShortArray(1600) // 100 мс
        val utt = ShortArray(rate * 20)
        var uttLen = 0
        var wasBusy = false
        while (running) {
            val n = rec.read(buf, 0, buf.size)
            if (n <= 0) continue
            // пока говорит переводчик: приглушаем звонок и не слушаем (защита от эха)
            val busy = pending.get() > 0 || System.currentTimeMillis() < tailEnd
            if (busy) {
                ducker?.duck()
                wasBusy = true
                continue
            }
            ducker?.restore()
            if (wasBusy) {
                recA.reset()
                recB.reset()
                uttLen = 0
                wasBusy = false
            }
            if (paused) continue
            val take = minOf(n, utt.size - uttLen)
            System.arraycopy(buf, 0, utt, uttLen, take)
            uttLen += take
            val endA = recA.acceptWaveForm(buf, n)
            val endB = recB.acceptWaveForm(buf, n)
            if (endA || endB) {
                val ja = if (endA) recA.result else recA.finalResult
                val jb = if (endB) recB.result else recB.finalResult
                val samples = utt.copyOf(uttLen)
                uttLen = 0
                handleUtterance(ja, jb, samples)
            } else if (uttLen >= utt.size) {
                uttLen = 0
            }
        }
        try { rec.stop() } catch (_: Throwable) {}
        rec.release()
    }

    private fun parse(json: String): Pair<String, Double> {
        val o = JSONObject(json)
        val text = o.optString("text")
        var score = 0.0
        val arr = o.optJSONArray("result")
        if (arr != null) {
            for (i in 0 until arr.length()) score += arr.getJSONObject(i).optDouble("conf", 0.0)
        }
        return Pair(text, score)
    }

    private fun handleUtterance(ja: String, jb: String, pcm: ShortArray) {
        val a = parse(ja)
        val b = parse(jb)
        if (maxOf(a.second, b.second) < 0.8) return
        val fromMine = a.second >= b.second
        val text = if (fromMine) a.first else b.first
        if (text.isBlank()) return
        val src = if (fromMine) myCode else theirCode
        val tgt = if (fromMine) theirCode else myCode
        val f0 = PitchDetector.medianF0(pcm, rate)
        translate(text, src, tgt) { out ->
            speak(out, tgt, f0)
            showCaption("$text\n→ $out")
        }
    }

    // ---------- Перевод (ML Kit, офлайн) ----------
    private fun translatorFor(src: String, tgt: String): Translator = synchronized(translators) {
        translators.getOrPut("$src>$tgt") {
            Translation.getClient(
                TranslatorOptions.Builder().setSourceLanguage(src).setTargetLanguage(tgt).build())
        }
    }

    private fun prefetch(src: String, tgt: String) {
        translatorFor(src, tgt).downloadModelIfNeeded(DownloadConditions.Builder().build())
            .addOnFailureListener { status("Нет интернета: пакет перевода $src→$tgt не скачан") }
    }

    private fun translate(text: String, src: String, tgt: String, done: (String) -> Unit) {
        val tr = translatorFor(src, tgt)
        tr.downloadModelIfNeeded(DownloadConditions.Builder().build())
            .addOnSuccessListener {
                tr.translate(text)
                    .addOnSuccessListener { done(it) }
                    .addOnFailureListener { status("Ошибка перевода") }
            }
            .addOnFailureListener { status("Нет интернета: пакет перевода не скачан") }
    }

    // ---------- Озвучка (мягкий голос, высота как у говорящего) ----------
    private fun initTts() {
        tts = TextToSpeech(this) { st ->
            if (st == TextToSpeech.SUCCESS) {
                ttsReady = true
                tts?.setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) { finishSpeech() }
                    override fun onError(utteranceId: String?) { finishSpeech() }
                })
            } else {
                status("Синтез речи недоступен на этом телефоне")
            }
        }
    }

    private fun finishSpeech() {
        pending.decrementAndGet()
        tailEnd = System.currentTimeMillis() + 500
    }

    private fun voiceParams(f0: Float): Pair<Float, Float> {
        if (f0 <= 0f) return Pair(1.0f, 0.93f)
        return if (f0 < 165f) {
            val k = (f0.coerceIn(85f, 165f) - 85f) / 80f       // 0 = очень низкий голос
            Pair(if (baseFemale) 0.70f + k * 0.25f else 0.85f + k * 0.15f, 0.92f)
        } else {
            val k = (f0.coerceIn(165f, 260f) - 165f) / 95f     // 1 = очень высокий голос
            Pair(if (baseFemale) 1.0f + k * 0.3f else 1.25f + k * 0.25f, 0.95f)
        }
    }

    private fun speak(text: String, lang: String, f0: Float) {
        val t = tts ?: return
        if (!ttsReady) { status("Голос ещё не готов"); return }
        val res = t.setLanguage(Locale.forLanguageTag(lang))
        if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
            status("Нет голоса для языка $lang. Настройки телефона → Синтез речи")
            return
        }
        val p = voiceParams(f0)
        t.setPitch(p.first)
        t.setSpeechRate(p.second)
        pending.incrementAndGet()
        ducker?.duck()
        val r = t.speak(text, TextToSpeech.QUEUE_ADD, null, "u" + System.nanoTime())
        if (r != TextToSpeech.SUCCESS) pending.decrementAndGet()
    }

    // ---------- Плавающая кнопка и субтитры ----------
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
        button = tv

        val cap = TextView(this)
        cap.setTextColor(Color.WHITE)
        cap.textSize = 15f
        cap.setPadding(24, 16, 24, 16)
        val capBg = GradientDrawable()
        capBg.cornerRadius = 24f
        capBg.setColor(Color.parseColor("#CC000000"))
        cap.background = capBg
        cap.visibility = View.GONE
        val clp = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT)
        clp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        clp.y = 140
        manager.addView(cap, clp)
        caption = cap
    }

    private fun togglePause(tv: TextView) {
        paused = !paused
        (tv.background as GradientDrawable).setColor(Color.parseColor(if (paused) "#757575" else "#2E7D32"))
        tv.text = if (paused) "⏸" else "🌐"
    }

    private fun showCaption(s: String) {
        ui.post {
            val c = caption ?: return@post
            c.text = s
            c.visibility = View.VISIBLE
            ui.removeCallbacksAndMessages(capToken)
            ui.postAtTime({ c.visibility = View.GONE }, capToken, SystemClock.uptimeMillis() + 6000)
        }
    }

    private fun status(s: String) {
        ui.post { Toast.makeText(this, s, Toast.LENGTH_SHORT).show() }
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

    override fun onDestroy() {
        running = false
        ducker?.restore()
        try { tts?.stop(); tts?.shutdown() } catch (_: Throwable) {}
        synchronized(translators) { translators.values.forEach { try { it.close() } catch (_: Throwable) {} } }
        button?.let { try { wm?.removeView(it) } catch (_: Throwable) {} }
        caption?.let { try { wm?.removeView(it) } catch (_: Throwable) {} }
        super.onDestroy()
    }
}
