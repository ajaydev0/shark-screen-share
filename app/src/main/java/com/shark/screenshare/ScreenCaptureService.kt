package com.shark.screenshare

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import android.Manifest
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import java.io.ByteArrayOutputStream
import org.json.JSONObject
import java.io.IOException
import java.security.SecureRandom
import java.util.Locale

class ScreenCaptureService : Service() {

    companion object {
        private const val TAG = "ScreenCapture"
        const val ACTION_START = "com.shark.screenshare.START"
        const val ACTION_STOP = "com.shark.screenshare.STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_RELAY_URL = "relay_url"
        const val ACTION_SET_CONTROL = "com.shark.screenshare.SET_CONTROL"
        const val EXTRA_CONTROL = "control"
        const val EXTRA_REQUIRE_PIN = "require_pin"
        const val EXTRA_CUSTOM_ROOM = "custom_room"
        const val EXTRA_CUSTOM_PIN = "custom_pin"
        const val EXTRA_AUDIO = "audio"
        private val ROOM_REGEX = Regex("^[A-Z0-9]{6}$")
        private val PIN_REGEX = Regex("^\\d{6}$")
        const val PORT = 8080

        private const val CHANNEL_ID = "screen_share"
        private const val NOTIFICATION_ID = 1
        private const val MAX_WIDTH = 720           // downscale for smooth streaming over Wi-Fi
        private const val JPEG_QUALITY = 60
        private const val MIN_FRAME_INTERVAL_MS = 66L // ~15 fps cap

        private const val ROOM_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        private const val DEFAULT_ROOM = "MAIN"

        /** Current sharing state; only modified on the main thread. */
        @Volatile var state = ShareState()
            private set

        val isRunning: Boolean get() = state.running

        /** UI listener, always invoked on the main thread. */
        var onStateChanged: ((ShareState) -> Unit)? = null

        fun startIntent(
            context: Context, resultCode: Int, data: Intent, relayUrl: String?,
            control: Boolean, requirePin: Boolean, customRoom: String?, customPin: String?, audio: Boolean,
        ) = Intent(context, ScreenCaptureService::class.java).apply {
            action = ACTION_START
            putExtra(EXTRA_RESULT_CODE, resultCode)
            putExtra(EXTRA_RESULT_DATA, data)
            putExtra(EXTRA_RELAY_URL, relayUrl)
            putExtra(EXTRA_CONTROL, control)
            putExtra(EXTRA_REQUIRE_PIN, requirePin)
            putExtra(EXTRA_CUSTOM_ROOM, customRoom)
            putExtra(EXTRA_CUSTOM_PIN, customPin)
            putExtra(EXTRA_AUDIO, audio)
        }

        fun controlIntent(context: Context, enabled: Boolean) =
            Intent(context, ScreenCaptureService::class.java)
                .setAction(ACTION_SET_CONTROL)
                .putExtra(EXTRA_CONTROL, enabled)

        fun stopIntent(context: Context) =
            Intent(context, ScreenCaptureService::class.java).setAction(ACTION_STOP)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val frames = FrameBuffer()

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var server: MjpegServer? = null
    private var relay: RelayClient? = null
    private var audioCapture: AudioCapture? = null
    private var active = false
    private val random = SecureRandom()

    // capture-thread state
    private var paddedBitmap: Bitmap? = null
    private var lastFrameAt = 0L
    private var processPending = false
    private val delayedProcess = Runnable { processPending = false; processLatestImage() }

    private var captureWidth = 0
    private var captureHeight = 0
    private var captureDpi = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopSharing()
            ACTION_SET_CONTROL -> {
                if (!active) return START_NOT_STICKY
                setControl(intent.getBooleanExtra(EXTRA_CONTROL, false))
            }
            ACTION_START -> {
                if (active) return START_NOT_STICKY
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val data = IntentCompat.getParcelableExtra(intent, EXTRA_RESULT_DATA, Intent::class.java)
                if (resultCode != Activity.RESULT_OK || data == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                val relayUrl = intent.getStringExtra(EXTRA_RELAY_URL)?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() }
                val requirePin = intent.getBooleanExtra(EXTRA_REQUIRE_PIN, true)
                val customRoom = intent.getStringExtra(EXTRA_CUSTOM_ROOM)
                val customPin = intent.getStringExtra(EXTRA_CUSTOM_PIN)
                val audio = intent.getBooleanExtra(EXTRA_AUDIO, false)
                // Must be in foreground (mediaProjection type) BEFORE obtaining the projection (Android 10+/14 rule)
                startInForeground()
                try {
                    startSharing(resultCode, data, relayUrl, requirePin, customRoom, customPin, audio)
                    setControl(intent.getBooleanExtra(EXTRA_CONTROL, false))
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to start sharing", e)
                    stopSharing()
                }
            }
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startSharing(
        resultCode: Int, data: Intent, relayUrl: String?, requirePin: Boolean,
        customRoom: String?, customPin: String?, audio: Boolean,
    ) {
        active = true
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val mp = mpm.getMediaProjection(resultCode, data) ?: throw IllegalStateException("Projection denied")
        projection = mp

        val thread = HandlerThread("screen-capture").also { it.start() }
        captureThread = thread
        val handler = Handler(thread.looper)
        captureHandler = handler

        // Required before createVirtualDisplay on Android 14+
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                mainHandler.post { stopSharing() }
            }
        }, mainHandler)

        computeCaptureSize()
        val reader = newImageReader(handler)
        imageReader = reader
        virtualDisplay = mp.createVirtualDisplay(
            "ScreenShare",
            captureWidth, captureHeight, captureDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface, null, handler
        )

        // Same Wi-Fi viewer (always on)
        val lanUrl = try {
            server = MjpegServer(PORT, frames).also { it.start() }
            NetworkUtils.localIpAddress()?.let { "http://$it:$PORT" }
        } catch (e: IOException) {
            if (relayUrl == null) throw IllegalStateException("Port $PORT is busy", e)
            Log.w(TAG, "Local server unavailable, internet sharing only", e)
            null
        }

        // Internet viewer through the relay server (optional)
        var publicUrl: String? = null
        var shareUrl: String? = null
        var pin: String? = null
        if (relayUrl != null) {
            val cr = customRoom?.trim()?.uppercase()
            val room: String
            val viewPath: String
            when {
                cr.isNullOrEmpty() -> { room = DEFAULT_ROOM; viewPath = "v" }   // PIN-only single room
                ROOM_REGEX.matches(cr) -> { room = cr; viewPath = "view/$cr" } // named room
                else -> {                                                       // fallback: random
                    room = (1..6).map { ROOM_ALPHABET[random.nextInt(ROOM_ALPHABET.length)] }.joinToString("")
                    viewPath = "view/$room"
                }
            }
            pin = when {
                !requirePin -> null
                customPin != null && PIN_REGEX.matches(customPin) -> customPin
                else -> String.format(Locale.US, "%06d", random.nextInt(1_000_000))
            }
            // Shortest link for the default room with a PIN: put the PIN straight in the path (/123456).
            publicUrl = if (viewPath == "v" && pin != null) "$relayUrl/$pin" else "$relayUrl/$viewPath"
            shareUrl = when {
                viewPath == "v" && pin != null -> publicUrl            // PIN already in the path
                pin != null -> "$publicUrl#pin=$pin"                   // named room: PIN in the hash
                else -> publicUrl
            }
            relay = RelayClient(relayUrl, room, pin ?: "", frames, object : RelayClient.Listener {
                override fun onStatus(status: RelayClient.Status) = updateState { it.copy(relayStatus = status) }
                override fun onViewers(count: Int) = updateState { it.copy(viewers = count) }
                override fun onInput(msg: JSONObject) {
                    RemoteControlService.instance?.handle(msg)
                }
            }).also { it.start() }
        }

        // Internal app/media audio over the relay. No audio on the LAN-only path.
        var audioOn = false
        if (audio && relay != null) {
            val r = relay
            val cap = AudioCapture(mp) { pcm -> r?.sendAudio(pcm) }
            audioOn = runCatching { cap.start() }.getOrDefault(false)
            if (audioOn) audioCapture = cap else cap.stop()
        }

        updateState {
            ShareState(
                running = true,
                lanUrl = lanUrl,
                publicUrl = publicUrl,
                shareUrl = shareUrl,
                pin = pin,
                audioOn = audioOn,
                relayStatus = if (relayUrl != null) it.relayStatus ?: RelayClient.Status.CONNECTING else null,
                viewers = 0,
            )
        }
    }

    /** Touch control only turns on if the accessibility service is actually enabled. */
    private fun setControl(requested: Boolean) {
        val enabled = requested && RemoteControlService.isEnabled(this)
        relay?.setControlEnabled(enabled)
        updateState { it.copy(controlEnabled = enabled) }
    }

    private fun stopSharing() {
        active = false

        audioCapture?.stop()
        audioCapture = null
        relay?.stop()
        relay = null
        server?.stop()
        server = null

        val vd = virtualDisplay
        val reader = imageReader
        virtualDisplay = null
        imageReader = null
        val handler = captureHandler
        if (handler != null) {
            handler.removeCallbacks(delayedProcess)
            handler.post {
                vd?.release()
                reader?.close()
                paddedBitmap?.recycle()
                paddedBitmap = null
            }
        } else {
            vd?.release(); reader?.close()
        }
        captureThread?.quitSafely()
        captureThread = null
        captureHandler = null

        projection?.let { p ->
            projection = null
            runCatching { p.stop() }
        }
        frames.clear()

        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
        updateState { ShareState() }
    }

    override fun onDestroy() {
        if (active || projection != null) stopSharing()
        super.onDestroy()
    }

    // task removal notification guard
    override fun onTaskRemoved(rootIntent: Intent?) {
        if (active) {
            runCatching {
                // Skip re-posting when the app is already in the background so we don't
                // trigger unwanted notification updates while the user is outside the app.
                notifyIfInForeground(state)
            }
        }
        super.onTaskRemoved(rootIntent)
    }

    /** Handle rotation: resize the virtual display so the stream is never letterboxed. */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val handler = captureHandler ?: return
        val vd = virtualDisplay ?: return
        val oldW = captureWidth
        val oldH = captureHeight
        computeCaptureSize()
        if (oldW == captureWidth && oldH == captureHeight) return
        handler.post {
            val old = imageReader
            val reader = newImageReader(handler)
            imageReader = reader
            vd.resize(captureWidth, captureHeight, captureDpi)
            vd.surface = reader.surface
            old?.close()
        }
    }

    private fun newImageReader(handler: Handler): ImageReader =
        ImageReader.newInstance(captureWidth, captureHeight, PixelFormat.RGBA_8888, 2).apply {
            setOnImageAvailableListener({ onImageAvailable() }, handler)
        }

    @Suppress("DEPRECATION")
    private fun computeCaptureSize() {
        val wm = getSystemService(WindowManager::class.java)
        val (w, h) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.currentWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val dm = DisplayMetrics()
            wm.defaultDisplay.getRealMetrics(dm)
            dm.widthPixels to dm.heightPixels
        }
        val shortSide = minOf(w, h)
        val scale = if (shortSide > MAX_WIDTH) MAX_WIDTH.toFloat() / shortSide else 1f
        captureWidth = ((w * scale).toInt() / 2) * 2
        captureHeight = ((h * scale).toInt() / 2) * 2
        captureDpi = (resources.displayMetrics.densityDpi * scale).toInt().coerceAtLeast(120)
    }

    // ---- capture thread ----

    private fun onImageAvailable() {
        if (processPending) return
        val wait = MIN_FRAME_INTERVAL_MS - (SystemClock.uptimeMillis() - lastFrameAt)
        if (wait > 0) {
            // Leave the image in the reader; grab the newest one once the interval has passed,
            // so the final frame of any change is never dropped.
            processPending = true
            captureHandler?.postDelayed(delayedProcess, wait)
        } else {
            processLatestImage()
        }
    }

    private fun processLatestImage() {
        val reader = imageReader ?: return
        val image = try {
            reader.acquireLatestImage()
        } catch (e: IllegalStateException) {
            null
        } ?: return
        try {
            lastFrameAt = SystemClock.uptimeMillis()
            val plane = image.planes[0]
            val pixelStride = plane.pixelStride
            val rowPadding = plane.rowStride - pixelStride * image.width
            val paddedWidth = image.width + rowPadding / pixelStride

            val bmp = paddedBitmap?.takeIf { it.width == paddedWidth && it.height == image.height }
                ?: Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888).also {
                    paddedBitmap?.recycle()
                    paddedBitmap = it
                }
            bmp.copyPixelsFromBuffer(plane.buffer)

            val toEncode = if (paddedWidth == image.width) bmp
            else Bitmap.createBitmap(bmp, 0, 0, image.width, image.height)

            val out = ByteArrayOutputStream(64 * 1024)
            toEncode.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            if (toEncode !== bmp) toEncode.recycle()
            frames.publish(out.toByteArray())
        } catch (e: Exception) {
            Log.w(TAG, "Frame processing failed", e)
        } finally {
            image.close()
        }
    }

    // ---- notification / state ----

    private fun startInForeground() {
        createChannel()
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0
        ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(ShareState()), type)
    }

    private fun buildNotification(s: ShareState): Notification {
        val text = when {
            !s.running -> getString(R.string.notif_starting)
            s.publicUrl != null && s.pin != null -> getString(R.string.notif_internet, s.publicUrl, s.pin, s.viewers)
            s.publicUrl != null -> getString(R.string.notif_internet_nopin, s.publicUrl, s.viewers)
            s.lanUrl != null -> s.lanUrl
            else -> getString(R.string.no_network)
        }
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 1, stopIntent(this),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openApp)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.notif_stop), stop)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.notif_channel), NotificationManager.IMPORTANCE_LOW)
        )
    }

    // foreground-only notification update helper
    private fun notifyIfInForeground(s: ShareState) {
        // Android requires startForeground() for MediaProjection, but subsequent updates
        // are suppressed while the app is in the background.
        if (!AppStateUtils.isAppInBackground(this)) {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, buildNotification(s))
        }
    }

    // thread-safe state and notification update
    private fun updateState(change: (ShareState) -> ShareState) {
        mainHandler.post {
            if (!active && change(state).running) return@post // late callback after stop
            state = change(state)
            onStateChanged?.invoke(state)
            if (state.running) {
                notifyIfInForeground(state)
            }
        }
    }
}
