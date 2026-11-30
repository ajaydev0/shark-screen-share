package com.shark.screenshare.appcontrol

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Calls the Remote App Controller API and persists the last pending update so users can't bypass a
 * mandatory update by going offline. Fail-safe: any network/parse failure returns null and the app
 * continues normally (unless a cached pending update still applies).
 */
class AppControlService(private val context: Context) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(TIMEOUT, TimeUnit.SECONDS)
        .readTimeout(TIMEOUT, TimeUnit.SECONDS)
        .writeTimeout(TIMEOUT, TimeUnit.SECONDS)
        .build()

    /** @return the parsed response, or null when offline / failed / 404 / non-success. */
    suspend fun check(): AppControlModel? = withContext(Dispatchers.IO) {
        try {
            val url = ENDPOINT.toHttpUrl().newBuilder()
                .addQueryParameter("appId", context.packageName)
                .addQueryParameter("version", currentVersionName(context))
                .build()
            client.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext null
                val body = resp.body?.string().orEmpty()
                if (body.isBlank()) return@withContext null
                AppControlModel.fromJson(JSONObject(body)).takeIf { it.success }
            }
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val ENDPOINT = "https://all-app-controller.vercel.app/api/check"
        private const val TIMEOUT = 8L

        fun currentVersionName(context: Context): String = try {
            val pm = context.packageManager
            val pkg = context.packageName
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION") pm.getPackageInfo(pkg, 0)
            }
            info.versionName ?: "0.0.0"
        } catch (_: Exception) {
            "0.0.0"
        }
    }
}

/** SharedPreferences-backed anti-bypass store for a pending update. */
object AppControlStore {
    private const val PREF = "app_control"
    private const val KEY_UPDATE = "cached_pending_app_update"

    private fun prefs(c: Context) = c.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    fun cachePendingUpdate(c: Context, version: VersionControl) {
        prefs(c).edit().putString(KEY_UPDATE, version.toJson().toString()).apply()
    }

    fun clearPendingUpdate(c: Context) {
        prefs(c).edit().remove(KEY_UPDATE).apply()
    }

    fun cachedPendingUpdate(c: Context): VersionControl? {
        val raw = prefs(c).getString(KEY_UPDATE, null) ?: return null
        return try {
            VersionControl.fromJson(JSONObject(raw))
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Offline gate: show the mandatory update while the installed version is older than the cached
     * latest. Returns the cached update to show, or null (and clears stale cache) when up to date.
     */
    fun offlinePendingUpdate(c: Context): VersionControl? {
        val cached = cachedPendingUpdate(c) ?: return null
        val current = AppControlService.currentVersionName(c)
        return if (compareVersions(current, cached.latestVersion) < 0) {
            cached
        } else {
            clearPendingUpdate(c)
            null
        }
    }

    /** Semantic compare: negative if a < b, 0 if equal, positive if a > b (so 1.0.9 < 1.0.10). */
    fun compareVersions(a: String, b: String): Int {
        val pa = a.trim().split(".")
        val pb = b.trim().split(".")
        val n = maxOf(pa.size, pb.size)
        for (i in 0 until n) {
            val x = pa.getOrNull(i)?.takeWhile { it.isDigit() }?.toIntOrNull() ?: 0
            val y = pb.getOrNull(i)?.takeWhile { it.isDigit() }?.toIntOrNull() ?: 0
            if (x != y) return x - y
        }
        return 0
    }
}
