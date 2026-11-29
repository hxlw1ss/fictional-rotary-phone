package com.voicebridge

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat

class MainActivity : Activity() {
    private val langs = listOf("Русский", "Испанский", "Английский", "Немецкий", "Французский",
        "Итальянский", "Португальский", "Турецкий", "Китайский", "Японский", "Арабский",
        "Украинский", "Польский")
    private val voices = listOf("marin", "cedar", "alloy", "ash", "ballad", "coral",
        "echo", "sage", "shimmer", "verse")

    private lateinit var keyInput: EditText
    private lateinit var myLang: Spinner
    private lateinit var theirLang: Spinner
    private lateinit var voiceSpin: Spinner
    private lateinit var duckBar: SeekBar
    private lateinit var duckLabel: TextView

    private fun spinner(items: List<String>, selected: String): Spinner {
        val s = Spinner(this)
        s.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, items)
        s.setSelection(items.indexOf(selected).coerceAtLeast(0))
        return s
    }

    private fun label(t: String): TextView {
        val v = TextView(this)
        v.text = t
        v.setPadding(0, 32, 0, 4)
        return v
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("vb", MODE_PRIVATE)
        val pad = (24 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(pad, pad * 2, pad, pad)

        val title = TextView(this)
        title.text = "VoiceBridge\nЖивой голосовой переводчик"
        title.textSize = 22f
        title.gravity = Gravity.CENTER
        root.addView(title)

        keyInput = EditText(this)
        keyInput.hint = "OpenAI API key (sk-...)"
        keyInput.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        keyInput.setText(prefs.getString("key", ""))
        root.addView(label("API ключ"))
        root.addView(keyInput)

        myLang = spinner(langs, prefs.getString("my", "Русский")!!)
        theirLang = spinner(langs, prefs.getString("their", "Испанский")!!)
        voiceSpin = spinner(voices, prefs.getString("voice", "marin")!!)
        root.addView(label("Мой язык"))
        root.addView(myLang)
        root.addView(label("Язык собеседника"))
        root.addView(theirLang)
        root.addView(label("Голос переводчика"))
        root.addView(voiceSpin)

        duckLabel = TextView(this)
        duckBar = SeekBar(this)
        duckBar.max = 100
        duckBar.progress = prefs.getInt("duck", 25)
        duckLabel.text = "Громкость звонка, пока говорит ИИ: ${duckBar.progress}%"
        duckBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                duckLabel.text = "Громкость звонка, пока говорит ИИ: $p%"
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
        root.addView(label(""))
        root.addView(duckLabel)
        root.addView(duckBar)

        val startBtn = Button(this)
        startBtn.text = "▶ Запустить переводчик"
        startBtn.setOnClickListener { start() }
        root.addView(startBtn)

        val stopBtn = Button(this)
        stopBtn.text = "■ Остановить"
        stopBtn.setOnClickListener {
            stopService(Intent(this, TranslatorService::class.java))
        }
        root.addView(stopBtn)

        val help = TextView(this)
        help.text = "\nКак пользоваться:\n" +
            "1. Нажми «Запустить», затем открой Telegram/WhatsApp и начни звонок.\n" +
            "2. Включи громкую связь.\n" +
            "3. Кнопка 🌐 поверх экрана: нажатие = пауза, долгое нажатие = выключить.\n" +
            "4. Выключить можно и из шторки уведомлений."
        root.addView(help)

        val scroll = ScrollView(this)
        scroll.addView(root)
        setContentView(scroll)
    }

    private fun start() {
        val key = keyInput.text.toString().trim()
        if (key.isEmpty()) { toast("Введи API key"); return }
        getSharedPreferences("vb", MODE_PRIVATE).edit()
            .putString("key", key)
            .putString("my", myLang.selectedItem.toString())
            .putString("their", theirLang.selectedItem.toString())
            .putString("voice", voiceSpin.selectedItem.toString())
            .putInt("duck", duckBar.progress)
            .apply()

        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) perms.add(Manifest.permission.POST_NOTIFICATIONS)
        if (perms.any { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }) {
            requestPermissions(perms.toTypedArray(), 1)
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            toast("Разреши показ поверх других приложений и вернись назад")
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        val i = Intent(this, TranslatorService::class.java)
            .putExtra("key", key)
            .putExtra("my", myLang.selectedItem.toString())
            .putExtra("their", theirLang.selectedItem.toString())
            .putExtra("voice", voiceSpin.selectedItem.toString())
            .putExtra("duck", duckBar.progress)
        ContextCompat.startForegroundService(this, i)
        toast("Переводчик запущен. Открывай звонок!")
    }

    override fun onRequestPermissionsResult(code: Int, p: Array<out String>, r: IntArray) {
        super.onRequestPermissionsResult(code, p, r)
        if (r.isNotEmpty() && r.all { it == PackageManager.PERMISSION_GRANTED }) start()
        else toast("Нужно разрешение на микрофон")
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
}
