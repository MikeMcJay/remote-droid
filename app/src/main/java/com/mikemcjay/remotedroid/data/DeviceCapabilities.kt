package com.mikemcjay.remotedroid.data

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

object DeviceCapabilities {
    const val ANDROID_AUTO_PACKAGE = "com.google.android.projection.gearhead"

    /**
     * Returns true when Android Auto is installed and queryable on the current device.
     */
    @Suppress("DEPRECATION")
    fun isAndroidAutoInstalled(context: Context): Boolean {
        return runCatching {
            val pm = context.packageManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(ANDROID_AUTO_PACKAGE, PackageManager.PackageInfoFlags.of(0L))
            } else {
                pm.getPackageInfo(ANDROID_AUTO_PACKAGE, 0)
            }
            true
        }.getOrDefault(false)
    }
}
