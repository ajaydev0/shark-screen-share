package com.shark.screenshare

import android.os.SystemClock
import android.util.Log
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Publishes JPEG frames to the relay server over a WebSocket. Reconnects automatically,
 * and only sends frames while at least one viewer is watching (saves mobile data).
 */
class RelayClient(
    serverUrl: String,
    room: String,
    pin: String,
    private val frames: FrameBuffer,
    private val listener: Listener,
) {
    enum class Status { CONNECTING, CONNECTED, RECONNECTING, REJECTED }

    interface Listener {
        fun onStatus(status: Status)
        fun onViewers(count: Int)
        fun onInput(msg: JSONObject)
    }

    @Volatile private var controlEnabled = false

    /** Tell the server (and so the viewers) whether touch control is allowed. */
    fun setControlEnabled(enabled: Boolean) {
        controlEnabled = enabled
        socket?.let { announceControl(it) }
    }

    private fun announceControl(ws: WebSocket) {
        ws.send(JSONObject().put("type", "control").put("enabled", controlEnabled).toString())
    }

    private val publishUrl: HttpUrl = serverUrl.trimEnd('/').toHttpUrl().newBuilder()
        .addPathSegments("ws/publish")
        .addQueryParameter("room", room)
        .apply { if (pin.isNotEmpty()) addQueryParameter("pin", pin) }
        .build()

    private val client = OkHttpClient.Builder()
        // Ping often so a dropped/half-open connection (e.g. a free host restarting) is
        // detected in a few seconds and the client reconnects.
        .pingInterval(8, TimeUnit.SECONDS)
        .connectTimeout(60, TimeUnit.SECONDS) // free hosting can take a while to wake up
        .build()
    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private val attempts = AtomicInteger(0)

    @Volatile private var running = false
    @Volatile private var socket: WebSocket? = null
    @Volatile private var viewers = 0
    @Volatile private var resendLatest = false
    private var sender: Thread? = null

    fun start() {
        running = true
        scheduler.execute { connect() }
        sender = thread(name = "relay-sender", isDaemon = true) { sendLoop() }
    }

    fun stop() {
        running = false
        sender?.interrupt()
        socket?.let {
            // Tell the server this is a deliberate stop (so viewers see "Screen share: Off").
            // A lost-internet disconnect never sends this, so the server keeps share "on".
            runCatching { it.send(JSONObject().put("type", "share").put("on", false).toString()) }
            it.close(1000, "stopped")
        }
        socket = null
        scheduler.shutdownNow()
        client.dispatcher.executorService.shutdown()
    }

    private fun connect() {
        if (!running) return
        Log.i(TAG, "connecting to $publishUrl")
        listener.onStatus(if (attempts.get() == 0) Status.CONNECTING else Status.RECONNECTING)
        val handled = AtomicBoolean(false)
        client.newWebSocket(Request.Builder().url(publishUrl).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                Log.i(TAG, "publish socket OPEN (http ${response.code})")
                if (!running) {
                    webSocket.close(1000, null)
                    return
                }
                socket = webSocket
                attempts.set(0)
                resendLatest = true
                announceControl(webSocket)
                listener.onStatus(Status.CONNECTED)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                runCatching {
                    val msg = JSONObject(text)
                    when (msg.optString("type")) {
                        "viewers" -> {
                            viewers = msg.optInt("count")
                            listener.onViewers(viewers)
                        }
                        "input" -> if (controlEnabled) listener.onInput(msg)
                    }
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                if (handled.compareAndSet(false, true)) onDisconnected(webSocket, code)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (handled.compareAndSet(false, true)) onDisconnected(webSocket, code)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.w(TAG, "publish socket FAILURE (http ${response?.code}): ${t.javaClass.simpleName}: ${t.message}")
                if (handled.compareAndSet(false, true)) onDisconnected(webSocket, null)
            }
        })
    }

    private fun onDisconnected(webSocket: WebSocket, code: Int?) {
        if (socket === webSocket) socket = null
        viewers = 0
        if (!running) return
        listener.onViewers(0)
        // Server refused this room (bad params / taken / replaced by another phone): don't loop.
        if (code == 4001 || code == 4009 || code == 4010) {
            listener.onStatus(Status.REJECTED)
            return
        }
        val n = attempts.incrementAndGet()
        val delayMs = minOf(15_000L, 1_000L shl minOf(n - 1, 4))
        listener.onStatus(Status.RECONNECTING)
        runCatching { scheduler.schedule({ connect() }, delayMs, TimeUnit.MILLISECONDS) }
    }

    private fun sendLoop() {
        var lastSeq = -1L
        var lastSentAt = 0L
        try {
            while (running) {
                val ws = socket
                if (ws == null || viewers == 0) {
                    Thread.sleep(200)
                    continue
                }
                if (resendLatest) {
                    resendLatest = false
                    lastSeq = -1L
                }
                val wait = MIN_INTERVAL_MS - (SystemClock.uptimeMillis() - lastSentAt)
                if (wait > 0) {
                    Thread.sleep(wait)
                    continue
                }
                val (seq, jpeg) = frames.awaitNewer(lastSeq, 1000) ?: continue
                if (seq == lastSeq) continue // screen unchanged
                if (ws.queueSize() > MAX_QUEUE_BYTES) { // network slower than capture: skip frames
                    Thread.sleep(30)
                    continue
                }
                if (ws.send(tagged(TYPE_VIDEO, jpeg))) {
                    lastSeq = seq
                    lastSentAt = SystemClock.uptimeMillis()
                }
            }
        } catch (_: InterruptedException) {
            // stopping
        }
    }

    /** Send one PCM audio chunk now (dropped if nobody is watching or the link is congested). */
    fun sendAudio(pcm: ByteArray) {
        val ws = socket ?: return
        if (!running || viewers == 0) return
        if (ws.queueSize() > MAX_QUEUE_BYTES) return
        ws.send(tagged(TYPE_AUDIO, pcm))
    }

    private fun tagged(type: Byte, body: ByteArray): ByteString {
        val out = ByteArray(body.size + 1)
        out[0] = type
        System.arraycopy(body, 0, out, 1, body.size)
        return out.toByteString()
    }

    private companion object {
        const val TAG = "RelayClient"
        const val MIN_INTERVAL_MS = 100L          // ~10 fps over the internet
        const val MAX_QUEUE_BYTES = 512L * 1024
        const val TYPE_VIDEO: Byte = 1
        const val TYPE_AUDIO: Byte = 2
    }
}
