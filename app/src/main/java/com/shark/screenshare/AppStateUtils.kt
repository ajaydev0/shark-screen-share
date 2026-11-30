package com.shark.screenshare

import android.app.ActivityManager
import android.content.Context

// app lifecycle and foreground state helpers
object AppStateUtils {

    // background state check
    fun isAppInBackground(context: Context): Boolean {
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        // Treat a missing process list as background so we avoid posting notifications
        // when the system does not expose foreground state.
        val runningProcesses = activityManager.runningAppProcesses ?: return true

        for (processInfo in runningProcesses) {
            // IMPORTANCE_FOREGROUND distinguishes a visible app UI from a process kept alive
            // solely by a foreground service (IMPORTANCE_FOREGROUND_SERVICE).
            if (processInfo.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND) {
                for (activeProcess in processInfo.pkgList) {
                    if (activeProcess == context.packageName) {
                        return false
                    }
                }
            }
        }
        return true
    }
}
