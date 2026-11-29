package com.voicebridge

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/** Скачивает и распаковывает бесплатные офлайн-модели распознавания речи Vosk (один раз). */
object ModelManager {
    val voskModels = mapOf(
        "ru" to "vosk-model-small-ru-0.22",
        "es" to "vosk-model-small-es-0.42",
        "en" to "vosk-model-small-en-us-0.15",
        "de" to "vosk-model-small-de-0.15",
        "fr" to "vosk-model-small-fr-0.22",
        "it" to "vosk-model-small-it-0.22",
        "pt" to "vosk-model-small-pt-0.3",
        "tr" to "vosk-model-small-tr-0.3",
        "zh" to "vosk-model-small-cn-0.22",
        "pl" to "vosk-model-small-pl-0.22",
        "uk" to "vosk-model-small-uk-v3-small",
    )

    fun dir(ctx: Context, code: String): File =
        File(File(ctx.filesDir, "vosk"), voskModels[code] ?: error("Нет модели для языка $code"))

    fun ready(ctx: Context, code: String): Boolean = File(dir(ctx, code), ".done").exists()

    fun download(ctx: Context, code: String, onProgress: (Int) -> Unit) {
        if (ready(ctx, code)) return
        val name = voskModels[code] ?: error("Нет модели для языка $code")
        val root = File(ctx.filesDir, "vosk")
        root.mkdirs()
        val zip = File(ctx.cacheDir, "$name.zip")

        val conn = URL("https://alphacephei.com/vosk/models/$name.zip").openConnection() as HttpURLConnection
        conn.connectTimeout = 20000
        conn.readTimeout = 30000
        if (conn.responseCode != 200) error("Сервер моделей ответил ${conn.responseCode}")
        val total = conn.contentLengthLong
        var done = 0L
        var lastPct = -1
        conn.inputStream.use { input ->
            FileOutputStream(zip).use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    done += n
                    if (total > 0) {
                        val pct = (done * 100 / total).toInt()
                        if (pct != lastPct) { lastPct = pct; onProgress(pct) }
                    }
                }
            }
        }

        val rootPath = root.canonicalPath
        ZipInputStream(zip.inputStream()).use { zin ->
            var e = zin.nextEntry
            while (e != null) {
                val f = File(root, e.name)
                if (!f.canonicalPath.startsWith(rootPath)) error("Плохой архив")
                if (e.isDirectory) {
                    f.mkdirs()
                } else {
                    f.parentFile?.mkdirs()
                    FileOutputStream(f).use { zin.copyTo(it) }
                }
                zin.closeEntry()
                e = zin.nextEntry
            }
        }
        File(dir(ctx, code), ".done").createNewFile()
        zip.delete()
    }
}
