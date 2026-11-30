package com.shark.screenshare

import android.util.Log
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * Tiny HTTP server:
 *   GET /          -> HTML viewer page
 *   GET /stream    -> MJPEG stream (multipart/x-mixed-replace)
 *   GET /snapshot  -> single JPEG
 */
class MjpegServer(private val port: Int, private val frames: FrameBuffer) {

    @Volatile private var running = false
    private var serverSocket: ServerSocket? = null
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val pool = Executors.newCachedThreadPool()

    fun start() {
        running = true
        val ss = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(port))
        }
        serverSocket = ss
        thread(name = "mjpeg-accept", isDaemon = true) {
            try {
                while (running) {
                    val socket = ss.accept()
                    clients += socket
                    pool.execute { handle(socket) }
                }
            } catch (e: IOException) {
                if (running) Log.e(TAG, "Accept loop failed", e)
            }
        }
    }

    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        clients.forEach { runCatching { it.close() } }
        clients.clear()
        pool.shutdownNow()
    }

    val clientCount: Int get() = clients.size

    private fun handle(socket: Socket) {
        try {
            socket.tcpNoDelay = true
            val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
            val requestLine = reader.readLine() ?: return
            // drain headers
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
            }
            val path = requestLine.split(" ").getOrNull(1)?.substringBefore('?') ?: "/"
            val out = socket.getOutputStream().buffered()
            when (path) {
                "/stream" -> stream(out)
                "/snapshot", "/snapshot.jpg" -> snapshot(out)
                "/" , "/index.html" -> html(out)
                else -> respond(out, "404 Not Found", "text/plain", "Not found".toByteArray())
            }
        } catch (_: IOException) {
            // client disconnected
        } catch (_: InterruptedException) {
            // server stopping
        } finally {
            clients -= socket
            runCatching { socket.close() }
        }
    }

    private fun stream(out: OutputStream) {
        out.write(
            ("HTTP/1.1 200 OK\r\n" +
                "Content-Type: multipart/x-mixed-replace; boundary=$BOUNDARY\r\n" +
                "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
                "Pragma: no-cache\r\n" +
                "Connection: close\r\n\r\n").toByteArray()
        )
        out.flush()
        var last = -1L
        while (running && !Thread.currentThread().isInterrupted) {
            val (seq, jpeg) = frames.awaitNewer(last, 2000) ?: continue
            last = seq
            out.write(
                ("--$BOUNDARY\r\n" +
                    "Content-Type: image/jpeg\r\n" +
                    "Content-Length: ${jpeg.size}\r\n\r\n").toByteArray()
            )
            out.write(jpeg)
            out.write("\r\n".toByteArray())
            out.flush()
        }
    }

    private fun snapshot(out: OutputStream) {
        val jpeg = frames.latest()
        if (jpeg == null) respond(out, "503 Service Unavailable", "text/plain", "No frame yet".toByteArray())
        else respond(out, "200 OK", "image/jpeg", jpeg)
    }

    private fun html(out: OutputStream) =
        respond(out, "200 OK", "text/html; charset=utf-8", VIEWER_HTML.toByteArray())

    private fun respond(out: OutputStream, status: String, type: String, body: ByteArray) {
        out.write(
            ("HTTP/1.1 $status\r\n" +
                "Content-Type: $type\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "Cache-Control: no-cache\r\n" +
                "Connection: close\r\n\r\n").toByteArray()
        )
        out.write(body)
        out.flush()
    }

    companion object {
        private const val TAG = "MjpegServer"
        private const val BOUNDARY = "sharkframe"

        private val VIEWER_HTML = """
            <!doctype html>
            <html><head>
            <meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <title>Screen Share</title>
            <style>
              html,body{margin:0;height:100%;background:#000;color:#ccc;font-family:system-ui,sans-serif}
              #wrap{display:flex;align-items:center;justify-content:center;height:100%}
              img{max-width:100%;max-height:100%;object-fit:contain;cursor:zoom-in}
              #bar{position:fixed;top:8px;left:8px;font-size:13px;background:#0008;padding:4px 10px;border-radius:12px}
              #bar b{color:#f44}
            </style></head>
            <body>
              <div id="bar"><b>&#9679; LIVE</b> &middot; tap to fullscreen</div>
              <div id="wrap"><img id="s" src="/stream" alt="Waiting for screen..."></div>
              <script>
                const img=document.getElementById('s');
                img.onclick=()=>{const e=document.documentElement;
                  (document.fullscreenElement?document.exitFullscreen():(e.requestFullscreen||e.webkitRequestFullscreen).call(e));};
                img.onerror=()=>setTimeout(()=>{img.src='/stream?'+Date.now()},1500);
              </script>
            </body></html>
        """.trimIndent()
    }
}
