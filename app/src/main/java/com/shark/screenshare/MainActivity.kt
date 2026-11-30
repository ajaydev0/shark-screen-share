package com.shark.screenshare

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.annotation.SuppressLint
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.core.net.toUri
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.shark.screenshare.appcontrol.AppControlService
import com.shark.screenshare.appcontrol.AppControlStore
import com.shark.screenshare.appcontrol.ServiceStatusActivity
import com.shark.screenshare.appcontrol.UpdateActivity
import com.shark.screenshare.databinding.ActivityMainBinding
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    private val projectionManager by lazy { getSystemService(MediaProjectionManager::class.java) }
    private val prefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }

    private val captureLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val data = result.data
            if (result.resultCode == Activity.RESULT_OK && data != null) {
                val relayUrl = prefs.getString(KEY_RELAY_URL, DEFAULT_RELAY_URL)
                    ?.takeIf { it.isNotBlank() } ?: DEFAULT_RELAY_URL
                val control = prefs.getBoolean(KEY_CONTROL, false)
                val requirePin = prefs.getBoolean(KEY_REQUIRE_PIN, true)
                val room = prefs.getString(KEY_ROOM, "")?.takeIf { it.isNotEmpty() }
                val pin = prefs.getString(KEY_PIN, "")?.takeIf { it.isNotEmpty() }
                val audio = prefs.getBoolean(KEY_AUDIO, false)
                ContextCompat.startForegroundService(
                    this, ScreenCaptureService.startIntent(
                        this, result.resultCode, data, relayUrl, control, requirePin, room, pin, audio
                    )
                )
            } else {
                Toast.makeText(this, R.string.capture_denied, Toast.LENGTH_SHORT).show()
            }
        }

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            // Sharing works without the notification, so continue either way
            requestScreenCapture()
        }

    // Used by the dedicated "Notifications" permission button (just refreshes the UI).
    private val notifButtonLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { refreshPermissionButtons() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.pinInput.setText(prefs.getString(KEY_PIN, ""))
        binding.audioSwitch.isChecked = prefs.getBoolean(KEY_AUDIO, false)
        binding.audioSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(KEY_AUDIO, checked).apply()
        }
        binding.pinSwitch.isChecked = prefs.getBoolean(KEY_REQUIRE_PIN, true)
        binding.pinSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(KEY_REQUIRE_PIN, checked).apply()
            binding.pinLayout.isEnabled = checked
        }
        binding.pinLayout.isEnabled = binding.pinSwitch.isChecked

        binding.controlSwitch.setOnCheckedChangeListener { button, checked ->
            if (!button.isPressed) return@setOnCheckedChangeListener // ignore programmatic changes
            if (checked && !RemoteControlService.isEnabled(this)) {
                button.isChecked = false
                MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.control_dialog_title)
                    .setMessage(R.string.control_dialog_msg)
                    .setPositiveButton(R.string.open_settings) { _, _ ->
                        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
                return@setOnCheckedChangeListener
            }
            prefs.edit().putBoolean(KEY_CONTROL, checked).apply()
            if (ScreenCaptureService.isRunning) {
                startService(ScreenCaptureService.controlIntent(this, checked))
            }
        }

        binding.toggleButton.setOnClickListener {
            if (ScreenCaptureService.isRunning) {
                startService(ScreenCaptureService.stopIntent(this))
            } else {
                startFlow()
            }
        }
        setupPermissionButtons()
        binding.shareButton.setOnClickListener {
            val s = ScreenCaptureService.state
            val text = s.shareUrl ?: s.publicUrl ?: return@setOnClickListener
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
            }, null))
        }

        checkRemoteAppControl()
    }

    /**
     * Remote App Controller: on startup, ask the dashboard whether the app is under maintenance or
     * has a pending update, and gate accordingly. Fail-safe — any failure lets the app continue,
     * except a previously-fetched mandatory update, which keeps gating even offline.
     */
    private fun checkRemoteAppControl() {
        lifecycleScope.launch {
            val model = AppControlService(this@MainActivity).check()
            if (model != null) {
                val service = model.service
                val version = model.version
                when {
                    !service.isActive ->
                        startActivity(ServiceStatusActivity.intent(this@MainActivity, service))
                    version != null && version.updateAvailable -> {
                        AppControlStore.cachePendingUpdate(this@MainActivity, version)
                        startActivity(UpdateActivity.intent(this@MainActivity, version))
                    }
                    else -> AppControlStore.clearPendingUpdate(this@MainActivity) // online, up to date
                }
            } else {
                // Offline / failed: still enforce a mandatory update fetched earlier (anti-bypass).
                AppControlStore.offlinePendingUpdate(this@MainActivity)?.let {
                    startActivity(UpdateActivity.intent(this@MainActivity, it))
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        // If the accessibility service was turned off in Settings, the switch must reflect that.
        if (prefs.getBoolean(KEY_CONTROL, false) && !RemoteControlService.isEnabled(this)) {
            prefs.edit().putBoolean(KEY_CONTROL, false).apply()
        }
        binding.controlSwitch.isChecked = prefs.getBoolean(KEY_CONTROL, false)
        refreshPermissionButtons() // also shows/hides the touch-control option
        ScreenCaptureService.onStateChanged = { render(it) }
        render(ScreenCaptureService.state)
    }

    override fun onStop() {
        ScreenCaptureService.onStateChanged = null
        super.onStop()
    }

    private fun startFlow() {
        // Server URL is baked in and hidden from the UI; a saved value (if any) still wins.
        val relayUrl = (prefs.getString(KEY_RELAY_URL, null)?.trim()?.trimEnd('/')
            ?.takeIf { it.toHttpUrlOrNull() != null }) ?: DEFAULT_RELAY_URL

        // Room code removed from the UI: always use the default PIN-only room.
        val room = ""

        val requirePin = binding.pinSwitch.isChecked
        val pin = binding.pinInput.text?.toString()?.trim().orEmpty()
        if (requirePin && pin.isNotEmpty() && !Regex("^\\d{6}$").matches(pin)) {
            binding.pinLayout.error = getString(R.string.invalid_pin)
            return
        }
        binding.pinLayout.error = null

        prefs.edit()
            .putString(KEY_RELAY_URL, relayUrl)
            .putString(KEY_ROOM, room)
            .putString(KEY_PIN, pin)
            .apply()

        if (relayUrl.isEmpty() && NetworkUtils.localIpAddress() == null) {
            Toast.makeText(this, R.string.no_network, Toast.LENGTH_LONG).show()
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            requestScreenCapture()
        }
    }

    private fun requestScreenCapture() {
        captureLauncher.launch(projectionManager.createScreenCaptureIntent())
    }

    // ---- per-permission buttons ----
    private fun setupPermissionButtons() {
        binding.btnNotif.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notifButtonLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                openAppDetails() // already granted / not needed: let the user review it
            }
        }
        binding.btnBattery.setOnClickListener {
            runCatching {
                @SuppressLint("BatteryLife")
                val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData("package:$packageName".toUri())
                startActivity(i)
            }.onFailure { runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } }
        }
        binding.btnAccessibility.setOnClickListener {
            runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        }
        binding.btnAutostart.setOnClickListener {
            // MIUI/Poco autostart manager; fall back to the app's details page.
            val miui = Intent().setClassName(
                "com.miui.securitycenter",
                "com.miui.permcenter.autostart.AutoStartManagementActivity"
            )
            if (!tryStart(miui)) openAppDetails()
            // Android has no API to read the autostart state, so mark it optimistically.
            prefs.edit().putBoolean(KEY_AUTOSTART_DONE, true).apply()
            binding.btnAutostart.setText(R.string.perm_autostart_ok)
        }
    }

    private fun refreshPermissionButtons() {
        val notifOk = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        binding.btnNotif.setText(if (notifOk) R.string.perm_notif_ok else R.string.perm_notif)

        val batteryOk = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        binding.btnBattery.setText(if (batteryOk) R.string.perm_battery_ok else R.string.perm_battery)

        val a11yOk = RemoteControlService.isEnabled(this)
        binding.btnAccessibility.setText(if (a11yOk) R.string.perm_accessibility_ok else R.string.perm_accessibility)
        // Touch-control option only appears once the Accessibility permission is granted.
        binding.controlGroup.visibility = if (a11yOk) View.VISIBLE else View.GONE

        // Autostart can't be detected by any API, so reflect the optimistic flag set on tap.
        binding.btnAutostart.setText(
            if (prefs.getBoolean(KEY_AUTOSTART_DONE, false)) R.string.perm_autostart_ok
            else R.string.perm_autostart
        )
    }

    private fun tryStart(intent: Intent): Boolean =
        runCatching { startActivity(intent); true }.getOrDefault(false)

    private fun openAppDetails() {
        tryStart(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).setData("package:$packageName".toUri())
        )
    }

    private fun copy(view: TextView) {
        val clipboard = getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText("Screen share link", view.text))
        Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show()
    }

    private fun render(s: ShareState) {
        binding.toggleButton.setText(if (s.running) R.string.stop_sharing else R.string.start_sharing)
        binding.statusText.setText(if (s.running) R.string.status_live else R.string.status_idle)

        binding.internetCard.visibility = if (s.running && s.publicUrl != null) View.VISIBLE else View.GONE
        binding.pinSwitch.isEnabled = !s.running
        binding.audioSwitch.isEnabled = !s.running
        binding.controlSwitch.isEnabled = !s.running
        binding.pinLayout.isEnabled = !s.running && binding.pinSwitch.isChecked
        if (s.publicUrl != null) {
            binding.pinText.text = if (s.pin != null)
                getString(R.string.pin_label, s.pin.chunked(3).joinToString(" "))
            else getString(R.string.no_pin_label)
            binding.relayStatusText.text = when (s.relayStatus) {
                RelayClient.Status.CONNECTED -> getString(R.string.relay_connected)
                RelayClient.Status.RECONNECTING -> getString(R.string.relay_reconnecting)
                RelayClient.Status.REJECTED -> getString(R.string.relay_rejected)
                else -> getString(R.string.relay_connecting)
            }
        }

        // LAN card also hidden to keep addresses off-screen.
        binding.lanCard.visibility = View.GONE
    }

    private companion object {
        const val KEY_RELAY_URL = "relay_url"
        const val KEY_CONTROL = "touch_control"
        const val KEY_REQUIRE_PIN = "require_pin"
        const val KEY_ROOM = "custom_room"
        const val KEY_PIN = "custom_pin"
        const val KEY_AUDIO = "share_audio"
        const val KEY_ASKED_BATTERY = "asked_battery"
        const val KEY_AUTOSTART = "autostart"
        const val KEY_AUTOSTART_DONE = "autostart_done"
        const val DEFAULT_RELAY_URL = "https://shark-wen5.onrender.com"
    }
}
