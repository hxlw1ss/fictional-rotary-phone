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
import android.widget.*
import androidx.core.content.ContextCompat

class MainActivity : Activity() {
    private lateinit var keyInput: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("vb", MODE_PRIVATE)
        val pad = (24 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
            gravity = Gravity.CENTER_HORIZONTAL
        }
        root.addView(TextView(this).apply { text = "VoiceBridge\nРусский ⇄ Español"; textSize = 22f; gravity = Gravity.CENTER })
        keyInput = EditText(this).apply {
            hint = "OpenAI API key (sk-...)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(prefs.getString("key", ""))
        }
        root.addView(keyInput)
        root.addView(Button(this).apply {
            text = "▶ Запустить переводчик"
            setOnClickListener { start(prefs.edit()) }
        })
        root.addView(Button(this).apply {
            text = "■ Остановить"
            setOnClickListener { stopService(Intent(this@MainActivity, TranslatorService::class.java)) }
        })
        root.addView(TextView(this).apply {
            text = "\nКак пользоваться:\n1. Запусти переводчик, открой Telegram/WhatsApp и начни звонок.\n" +
                "2. Включи громкую связь (лучше с Bluetooth-наушником для русской озвучки).\n" +
                "3. Нажми на плавающую кнопку 🌐, чтобы ставить перевод на паузу.\n" +
                "Пока ИИ говорит, громкость звонка автоматически приглушается."
        })
        setContentView(root)
    }

    private fun start(editor: android.content.SharedPreferences.Editor) {
        val key = keyInput.text.toString().trim()
        if (key.isEmpty()) { toast("Введи API key"); return }
        editor.putString("key", key).apply()
        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) perms += Manifest.permission.POST_NOTIFICATIONS
        if (perms.any { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }) {
            requestPermissions(perms.toTypedArray(), 1); return
        }
        if (!Settings.canDrawOverlays(this)) {
            toast("Разреши показ поверх других приложений")
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        ContextCompat.startForegroundService(this, Intent(this, TranslatorService::class.java).putExtra("key", key))
        toast("Переводчик запущен. Открывай звонок!")
    }

    override fun onRequestPermissionsResult(code: Int, p: Array<out String>, r: IntArray) {
        super.onRequestPermissionsResult(code, p, r)
        start(getSharedPreferences("vb", MODE_PRIVATE).edit())
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
}
