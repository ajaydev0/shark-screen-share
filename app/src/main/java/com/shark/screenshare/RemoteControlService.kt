package com.shark.screenshare

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import org.json.JSONObject

/**
 * Performs taps / swipes / system buttons sent by remote viewers.
 * Must be enabled by the user in Settings → Accessibility (Android requirement).
 * Coordinates arrive normalized (0..1) relative to the shared screen.
 */
class RemoteControlService : AccessibilityService() {

    companion object {
        @Volatile var instance: RemoteControlService? = null
            private set

        fun isEnabled(context: Context): Boolean {
            val expected = ComponentName(context, RemoteControlService::class.java)
            val enabled = Settings.Secure.getString(
                context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            return enabled.split(':').any { ComponentName.unflattenFromString(it) == expected }
        }
    }

    private val main = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        instance = this
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    fun handle(msg: JSONObject) {
        main.post {
            when (msg.optString("action")) {
                "tap" -> stroke(msg.unit("x"), msg.unit("y"), msg.unit("x"), msg.unit("y"), 50)
                "longpress" -> stroke(
                    msg.unit("x"), msg.unit("y"), msg.unit("x"), msg.unit("y"),
                    msg.optLong("duration", 800).coerceIn(500, 3000)
                )
                "swipe" -> stroke(
                    msg.unit("x1"), msg.unit("y1"), msg.unit("x2"), msg.unit("y2"),
                    msg.optLong("duration", 300).coerceIn(50, 3000)
                )
                "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
                "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
                "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
                "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
            }
        }
    }

    private fun JSONObject.unit(key: String) = optDouble(key, 0.0).toFloat().coerceIn(0f, 1f)

    @Suppress("DEPRECATION")
    private fun stroke(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        val display = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val dm = DisplayMetrics().also { display.getRealMetrics(it) }
        val maxX = (dm.widthPixels - 1).toFloat()
        val maxY = (dm.heightPixels - 1).toFloat()
        val path = Path().apply {
            moveTo(x1 * maxX, y1 * maxY)
            lineTo(x2 * maxX, y2 * maxY)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()
        dispatchGesture(gesture, null, null)
    }
}
