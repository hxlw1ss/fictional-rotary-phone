package com.voicebridge

import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject

/** WebSocket-клиент OpenAI Realtime: голос на входе -> переведённый голос на выходе. */
class RealtimeClient(
    private val apiKey: String,
    private val voice: String,
    private val instructions: String,
    private val onAudio: (ByteArray) -> Unit,
    private val onStatus: (String) -> Unit,
) {
    private val http = OkHttpClient()
    private var ws: WebSocket? = null
    @Volatile var ready = false

    fun connect() {
        val req = Request.Builder()
            .url("wss://api.openai.com/v1/realtime?model=gpt-realtime")
            .addHeader("Authorization", "Bearer $apiKey")
            .build()
        ws = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val input = JSONObject()
                    .put("format", JSONObject().put("type", "audio/pcm").put("rate", 24000))
                    .put("turn_detection", JSONObject().put("type", "server_vad"))
                val output = JSONObject()
                    .put("format", JSONObject().put("type", "audio/pcm").put("rate", 24000))
                    .put("voice", voice)
                val session = JSONObject()
                    .put("type", "realtime")
                    .put("instructions", instructions)
                    .put("output_modalities", org.json.JSONArray().put("audio"))
                    .put("audio", JSONObject().put("input", input).put("output", output))
                val msg = JSONObject().put("type", "session.update").put("session", session)
                webSocket.send(msg.toString())
                ready = true
                onStatus("Подключено")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val e = JSONObject(text)
                when (e.optString("type")) {
                    "response.output_audio.delta", "response.audio.delta" ->
                        onAudio(Base64.decode(e.getString("delta"), Base64.DEFAULT))
                    "error" -> onStatus("Ошибка: " + e.optJSONObject("error")?.optString("message"))
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                ready = false
                onStatus("Сбой связи: ${t.message}")
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                ready = false
            }
        })
    }

    fun sendAudio(pcm: ByteArray, len: Int) {
        if (!ready) return
        val b64 = Base64.encodeToString(pcm, 0, len, Base64.NO_WRAP)
        ws?.send("{\"type\":\"input_audio_buffer.append\",\"audio\":\"$b64\"}")
    }

    fun close() {
        ready = false
        ws?.close(1000, null)
        http.dispatcher.executorService.shutdown()
    }
}
