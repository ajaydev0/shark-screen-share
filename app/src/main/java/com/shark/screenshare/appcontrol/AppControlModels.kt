package com.shark.screenshare.appcontrol

import org.json.JSONObject

/** Remote service state (maintenance / off / active). Defensive parsing: missing fields never crash. */
data class ServiceControl(
    val status: String = "active",
    val isActive: Boolean = true,
    val isMaintenance: Boolean = false,
    val isOff: Boolean = false,
    val title: String = "",
    val message: String = "",
    val useDefaultNotice: Boolean = true,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("status", status).put("isActive", isActive).put("isMaintenance", isMaintenance)
        .put("isOff", isOff).put("title", title).put("message", message)
        .put("useDefaultNotice", useDefaultNotice)

    companion object {
        fun fromJson(o: JSONObject?): ServiceControl {
            if (o == null) return ServiceControl()
            return ServiceControl(
                status = o.optString("status", "active"),
                isActive = o.optBoolean("isActive", true),
                isMaintenance = o.optBoolean("isMaintenance", false),
                isOff = o.optBoolean("isOff", false),
                title = o.optString("title", ""),
                message = o.optString("message", ""),
                useDefaultNotice = o.optBoolean("useDefaultNotice", true),
            )
        }
    }
}

/** Remote version/update state. */
data class VersionControl(
    val clientVersion: String = "",
    val latestVersion: String = "",
    val updateEnabled: Boolean = false,
    val updateAvailable: Boolean = false,
    val forceUpdate: Boolean = false,
    val updateTitle: String = "",
    val releaseNotes: String = "",
    val useDefaultMessage: Boolean = true,
    val updateUrl: String = "",
    val updateSource: String = "",
) {
    fun toJson(): JSONObject = JSONObject()
        .put("clientVersion", clientVersion).put("latestVersion", latestVersion)
        .put("updateEnabled", updateEnabled).put("updateAvailable", updateAvailable)
        .put("forceUpdate", forceUpdate).put("updateTitle", updateTitle)
        .put("releaseNotes", releaseNotes).put("useDefaultMessage", useDefaultMessage)
        .put("updateUrl", updateUrl).put("updateSource", updateSource)

    companion object {
        fun fromJson(o: JSONObject?): VersionControl {
            if (o == null) return VersionControl()
            return VersionControl(
                clientVersion = o.optString("clientVersion", ""),
                latestVersion = o.optString("latestVersion", ""),
                updateEnabled = o.optBoolean("updateEnabled", false),
                updateAvailable = o.optBoolean("updateAvailable", false),
                forceUpdate = o.optBoolean("forceUpdate", false),
                updateTitle = o.optString("updateTitle", ""),
                releaseNotes = o.optString("releaseNotes", ""),
                useDefaultMessage = o.optBoolean("useDefaultMessage", true),
                updateUrl = o.optString("updateUrl", ""),
                updateSource = o.optString("updateSource", ""),
            )
        }
    }
}

/** Full response from /api/check. */
data class AppControlModel(
    val success: Boolean = false,
    val appId: String = "",
    val platform: String = "",
    val service: ServiceControl = ServiceControl(),
    val version: VersionControl? = null,
) {
    companion object {
        fun fromJson(o: JSONObject?): AppControlModel {
            if (o == null) return AppControlModel()
            return AppControlModel(
                success = o.optBoolean("success", false),
                appId = o.optString("appId", ""),
                platform = o.optString("platform", ""),
                service = ServiceControl.fromJson(o.optJSONObject("service")),
                version = o.optJSONObject("version")?.let { VersionControl.fromJson(it) },
            )
        }
    }
}
