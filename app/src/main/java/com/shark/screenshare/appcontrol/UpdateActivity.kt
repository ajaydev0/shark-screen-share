package com.shark.screenshare.appcontrol

import android.content.Context
import android.content.Intent
import android.graphics.RenderEffect
import android.graphics.Shader
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.shark.screenshare.R
import org.json.JSONObject

/**
 * Strictly mandatory, non-dismissible full-screen update gate: no Later/Cancel, Back locked, and a
 * heavy frosted dark backdrop so nothing behind is visible or tappable. Opening the update URL does
 * NOT close this screen, so the app stays locked until a newer build is installed.
 */
class UpdateActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_update)

        // Back button / gesture cannot dismiss the gate.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { /* blocked */ }
        })

        applyFrostedBackdrop()
        render(VersionControl.fromJson(parseExtra()))
    }

    private fun parseExtra(): JSONObject? =
        intent.getStringExtra(EXTRA_VERSION)?.let { runCatching { JSONObject(it) }.getOrNull() }

    private fun applyFrostedBackdrop() {
        val root = findViewById<View>(R.id.updateRoot)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Blur whatever is behind this (translucent) window + a frosted dark scrim.
            root.setBackgroundColor(0xB8000000.toInt())
            runCatching {
                window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                window.attributes = window.attributes.apply { blurBehindRadius = 60 }
                root.setRenderEffect(RenderEffect.createBlurEffect(50f, 50f, Shader.TileMode.CLAMP))
            }
        } else {
            // Heavy opaque dark overlay on older devices.
            root.setBackgroundColor(0xEB000000.toInt())
        }
    }

    private fun render(v: VersionControl) {
        findViewById<TextView>(R.id.updateTitle).text =
            v.updateTitle.ifBlank { getString(R.string.upd_title_default) }
        findViewById<TextView>(R.id.versionPill).text =
            if (v.latestVersion.isBlank()) "Update" else "v${v.latestVersion}"
        findViewById<TextView>(R.id.releaseNotes).text =
            v.releaseNotes.ifBlank { getString(R.string.upd_message_default) }

        val button = findViewById<MaterialButton>(R.id.updateButton)
        button.text = when (v.updateSource) {
            "playstore" -> getString(R.string.upd_button_playstore)
            "website" -> getString(R.string.upd_button_website)
            else -> getString(R.string.upd_button_default)
        }
        button.setOnClickListener { openUrl(v.updateUrl) }
    }

    private fun openUrl(url: String) {
        if (url.isBlank()) {
            Toast.makeText(this, R.string.upd_no_link, Toast.LENGTH_SHORT).show()
            return
        }
        try {
            startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            // Intentionally do NOT finish(): if the user comes back without updating, stays locked.
        } catch (_: Exception) {
            Toast.makeText(this, R.string.upd_no_browser, Toast.LENGTH_LONG).show()
        }
    }

    companion object {
        private const val EXTRA_VERSION = "version_json"
        fun intent(c: Context, version: VersionControl): Intent =
            Intent(c, UpdateActivity::class.java)
                .putExtra(EXTRA_VERSION, version.toJson().toString())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
    }
}
