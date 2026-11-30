package com.example.securechat

import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * A single shared WebSocket connection to the relay server, owned by the
 * process. Activities register as listeners and filter the messages they care
 * about. Never holds plaintext or message history.
 */
object ChatService {

    interface Listener {
        fun onConnected() {}
        fun onMessage(obj: JSONObject) {}
        fun onClosed(code: Int, reason: String) {}
        fun onFailure(t: Throwable) {}
    }

    private var ws: WebSocket? = null
    private val listeners = CopyOnWriteArrayList<Listener>()
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    var connected = false
        private set

    fun addListener(l: Listener) = listeners.add(l)
    fun removeListener(l: Listener) = listeners.remove(l)

    fun connect(url: String) {
        disconnect()
        val client = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(30, TimeUnit.SECONDS)
            .build()
        val request = Request.Builder().url(url).build()
        ws = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                connected = true
                main.post { listeners.forEach { it.onConnected() } }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                runCatching { JSONObject(text) }.onSuccess { obj ->
                    main.post { listeners.forEach { it.onMessage(obj) } }
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                // Binary frames are not used by this protocol.
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                connected = false
                main.post { listeners.forEach { it.onClosed(code, reason) } }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                connected = false
                main.post { listeners.forEach { it.onFailure(t) } }
            }
        })
    }

    fun send(obj: JSONObject) {
        ws?.send(obj.toString())
    }

    fun disconnect() {
        try { ws?.close(1000, null) } catch (_: Exception) {}
        ws = null
        connected = false
    }
}
