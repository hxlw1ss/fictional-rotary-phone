package com.voicebridge

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat

class MainActivity : Activity() {
    private val langs = linkedMapOf(
        "Русский" to "ru", "Испанский" to "es", "Английский" to "en", "Немецкий" to "de",
        "Французский" to "fr", "Итальянский" to "it", "Португальский" to "pt",
        "Турецкий" to "tr", "Китайский" to "zh", "Польский" to "pl", "Украинский" to "uk",
    )
    private lateinit var myLang: Spinner
    private lateinit var theirLang: Spinner
    private lateinit var duckBar: SeekBar
    private lateinit var duckLabel: TextView
    private lateinit var femaleBox: CheckBox
    private lateinit var status: TextView
    private var busy = false

    private fun spinner(selected: String): Spinner {
        val s = Spinner(this)
        val items = langs.keys.toList()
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
        title.text = "VoiceBridge (бесплатно)\nПеревод прямо на телефоне"
        title.textSize = 22f
        title.gravity = Gravity.CENTER
        root.addView(title)

        myLang = spinner(prefs.getString("my", "Русский")!!)
        theirLang = spinner(prefs.getString("their", "Испанский")!!)
        root.addView(label("Мой язык"))
        root.addView(myLang)
        root.addView(label("Язык собеседника"))
        root.addView(theirLang)

        femaleBox = CheckBox(this)
        femaleBox.text = "Базовый голос озвучки на моём телефоне женский"
        femaleBox.isChecked = prefs.getBoolean("female", true)
        root.addView(label(""))
        root.addView(femaleBox)

        duckLabel = TextView(this)
        duckBar = SeekBar(this)
        duckBar.max = 100
        duckBar.progress = prefs.getInt("duck", 25)
        duckLabel.text = "Громкость звонка, пока говорит переводчик: ${duckBar.progress}%"
        duckBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                duckLabel.text = "Громкость звонка, пока говорит переводчик: $p%"
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
        root.addView(label(""))
        root.addView(duckLabel)
        root.addView(duckBar)

        status = TextView(this)
        status.setPadding(0, 24, 0, 0)

        val startBtn = Button(this)
        startBtn.text = "▶ Запустить переводчик"
        startBtn.setOnClickListener { start() }
        root.addView(startBtn)

        val stopBtn = Button(this)
        stopBtn.text = "■ Остановить"
        stopBtn.setOnClickListener {
            stopService(Intent(this, TranslatorService::class.java))
            status.text = "Остановлено"
        }
        root.addView(stopBtn)
        root.addView(status)

        val help = TextView(this)
        help.text = "\nКак пользоваться:\n" +
            "1. Первый запуск скачивает языковые модели (около 50 МБ на язык). Нужен интернет.\n" +
            "2. Открой звонок в Telegram/WhatsApp и включи громкую связь.\n" +
            "3. Кнопка 🌐 поверх экрана: нажатие = пауза, долгое нажатие = выключить.\n" +
            "4. Если мужской голос звучит женским (или наоборот), смени галочку выше.\n" +
            "5. Выключить можно и из шторки уведомлений."
        root.addView(help)

        val scroll = ScrollView(this)
        scroll.addView(root)
        setContentView(scroll)
    }

    private fun start() {
        if (busy) return
        val my = langs[myLang.selectedItem.toString()]!!
        val their = langs[theirLang.selectedItem.toString()]!!
        if (my == their) { toast("Выбери разные языки"); return }
        getSharedPreferences("vb", MODE_PRIVATE).edit()
            .putString("my", myLang.selectedItem.toString())
            .putString("their", theirLang.selectedItem.toString())
            .putBoolean("female", femaleBox.isChecked)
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

        busy = true
        val duck = duckBar.progress
        val female = femaleBox.isChecked
        Thread {
            try {
                for (code in listOf(my, their)) {
                    runOnUiThread { status.text = "Проверяю модель: $code" }
                    ModelManager.download(this, code) { p ->
                        runOnUiThread { status.text = "Скачиваю модель ($code): $p%" }
                    }
                }
                runOnUiThread {
                    val i = Intent(this, TranslatorService::class.java)
                        .putExtra("my", my)
                        .putExtra("their", their)
                        .putExtra("female", female)
                        .putExtra("duck", duck)
                    ContextCompat.startForegroundService(this, i)
                    status.text = "Запущено. Открывай звонок!"
                    busy = false
                }
            } catch (e: Exception) {
                runOnUiThread {
                    status.text = "Ошибка скачивания: ${e.message}"
                    busy = false
                }
            }
        }.start()
    }

    override fun onRequestPermissionsResult(code: Int, p: Array<out String>, r: IntArray) {
        super.onRequestPermissionsResult(code, p, r)
        if (r.isNotEmpty() && r.all { it == PackageManager.PERMISSION_GRANTED }) start()
        else toast("Нужно разрешение на микрофон")
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
}
