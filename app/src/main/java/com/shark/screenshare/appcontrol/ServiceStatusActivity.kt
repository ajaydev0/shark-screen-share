package com.shark.screenshare.appcontrol

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.shark.screenshare.R
import kotlinx.coroutines.launch
import org.json.JSONObject

/** Full-screen, non-dismissible screen shown while the remote service is not active. */
class ServiceStatusActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_service_status)

        // Block the Back button / gesture — the user can't leave until the service is active.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { /* blocked */ }
        })

        render(ServiceControl.fromJson(parseExtra()))

        findViewById<View>(R.id.retryButton).setOnClickListener { retry() }
    }

    private fun parseExtra(): JSONObject? =
        intent.getStringExtra(EXTRA_SERVICE)?.let { runCatching { JSONObject(it) }.getOrNull() }

    private fun render(s: ServiceControl) {
        val icon = findViewById<android.widget.ImageView>(R.id.statusIcon)
        val title = findViewById<android.widget.TextView>(R.id.statusTitle)
        val message = findViewById<android.widget.TextView>(R.id.statusMessage)

        icon.setImageResource(
            if (s.isOff) android.R.drawable.ic_lock_power_off else android.R.drawable.ic_popup_sync
        )
        title.text = s.title.ifBlank { getString(R.string.svc_title_default) }
        message.text = s.message.ifBlank { getString(R.string.svc_message_default) }
    }

    private fun retry() {
        val btn = findViewById<View>(R.id.retryButton)
        val progress = findViewById<View>(R.id.retryProgress)
        btn.isEnabled = false
        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            val model = AppControlService(this@ServiceStatusActivity).check()
            progress.visibility = View.GONE
            btn.isEnabled = true
            when {
                model == null -> { /* still offline/failed: stay, fail-safe keeps blocking screen */ }
                model.service.isActive -> {
                    // Service back on: let the app's normal update check (in MainActivity) take over.
                    finish()
                }
                else -> render(model.service)
            }
        }
    }

    companion object {
        private const val EXTRA_SERVICE = "service_json"
        fun intent(c: Context, service: ServiceControl): Intent =
            Intent(c, ServiceStatusActivity::class.java)
                .putExtra(EXTRA_SERVICE, service.toJson().toString())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
    }
}
