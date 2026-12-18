package dev.freefall.android.core

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.util.concurrent.TimeUnit

/**
 * The WebSocket to the brain on 127.0.0.1 (OkHttp). [connect] wires it to a
 * [ClientSession]: the session gets every message in order.
 */
class WsTransport private constructor(private val ws: WebSocket) : Transport {
    override fun sendText(text: String) = ws.send(text)
    override fun sendBinary(bytes: ByteArray) = ws.send(bytes.toByteString())
    override fun close() {
        ws.close(1000, "client closed")
    }

    companion object {
        private val client = OkHttpClient.Builder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .proxy(java.net.Proxy.NO_PROXY) // the brain is on loopback: never through a proxy
            .build()

        /**
         * Open the socket and build the session on it. `onOpen` runs once the
         * socket is up (send session.create there); `onFail` if it never opens
         * or drops.
         */
        fun connect(
            url: String,
            makeSession: (Transport) -> ClientSession,
            onOpen: (ClientSession) -> Unit,
            onFail: (String) -> Unit,
        ) {
            var session: ClientSession? = null
            val lock = Object()
            val request = Request.Builder().url(url).build()
            client.newWebSocket(request, object : WebSocketListener() {
                private fun get(ws: WebSocket): ClientSession = synchronized(lock) {
                    session ?: makeSession(WsTransport(ws)).also { session = it }
                }

                override fun onOpen(webSocket: WebSocket, response: Response) {
                    onOpen(get(webSocket))
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    get(webSocket).onText(text)
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    get(webSocket).onBinary(bytes.toByteArray())
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                    synchronized(lock) { session }?.onClosed(reason.ifEmpty { "brain closed the session ($code)" })
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val s = synchronized(lock) { session }
                    if (s == null || s.created == null) onFail(t.message ?: t.javaClass.simpleName)
                    s?.onClosed(t.message ?: "connection lost")
                }
            })
        }
    }
}
