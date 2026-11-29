package com.voicebridge

import android.util.Base64
import okhttp3.*
import org.json.JSONObject

/** WebSocket-клиент OpenAI Realtime: голос на входе -> переведённый голос на выходе. */
class RealtimeClient(
    private val apiKey: String,
    private val onAudio: (ByteArray) -> Unit,
    private val onStatus: (String) -> Unit,
) {
    private val http = OkHttpClient()
    private var ws: WebSocket? = null
    @Volatile var ready = false

    companion object {
        const val MODEL = "gpt-realtime"
        const val VOICE = "marin"
        const val INSTRUCTIONS =
            "You are a live voice interpreter between Russian and Spanish. " +
            "When you hear Spanish, say it in natural Russian. When you hear Russian, say it in natural Spanish. " +
            "Translate meaning and tone, not word by word. Never answer questions, never add comments, " +
            "never explain. If the speech is unclear, stay silent."
    }

    fun connect() {
        val req = Request.Builder()
            .url("wss://api.openai.com/v1/realtime?model=$MODEL")
            .addHeader("Authorization", "Bearer $apiKey")
            .build()
        ws = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(w: WebSocket, r: Response) {
                val session = JSONObject("""
                {"type":"session.update","session":{
                  "type":"realtime",
                  "instructions":${JSONObject.quote(INSTRUCTIONS)},
                  "output_modalities":["audio"],
                  "audio":{
                    "input":{"format":{"type":"audio/pcm","rate":24000},
                             "turn_detection":{"type":"server_vad"}},
                    "output":{"format":{"type":"audio/pcm","rate":24000},"voice":"$VOICE"}
                  }}}""")
                w.send(session.toString())
                ready = true
                onStatus("Подключено")
            }
            override fun onMessage(w: WebSocket, text: String) {
                val e = JSONObject(text)
                when (e.optString("type")) {
                    "response.output_audio.delta", "response.audio.delta" ->
                        onAudio(Base64.decode(e.getString("delta"), Base64.DEFAULT))
                    "error" -> onStatus("Ошибка: " + e.optJSONObject("error")?.optString("message"))
                }
            }
            override fun onFailure(w: WebSocket, t: Throwable, r: Response?) {
                ready = false; onStatus("Сбой связи: ${t.message}")
            }
            override fun onClosed(w: WebSocket, code: Int, reason: String) { ready = false }
        })
    }

    fun sendAudio(pcm: ByteArray, len: Int) {
        if (!ready) return
        val b64 = Base64.encodeToString(pcm, 0, len, Base64.NO_WRAP)
        ws?.send("""{"type":"input_audio_buffer.append","audio":"$b64"}""")
    }

    fun close() { ready = false; ws?.close(1000, null); http.dispatcher.executorService.shutdown() }
}
