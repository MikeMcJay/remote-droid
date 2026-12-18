package com.mikemcjay.remotedroid.data

import android.content.Context
import androidx.core.content.pm.PackageInfoCompat

data class AppVersionInfo(
    val versionName: String,
    val versionCode: Long
) {
    companion object {
        private const val FALLBACK_VERSION_NAME = "2.3.0"
        private const val FALLBACK_VERSION_CODE = 12L

        /**
         * Reads app version metadata from PackageManager so callers do not depend on
         * IDE-indexed generated BuildConfig classes.
         */
        @Suppress("DEPRECATION")
        fun read(context: Context): AppVersionInfo {
            return runCatching {
                val packageInfo = context.packageManager.getPackageInfo(context.packageName, 0)
                val name = packageInfo.versionName?.takeIf { it.isNotBlank() } ?: FALLBACK_VERSION_NAME
                val code = PackageInfoCompat.getLongVersionCode(packageInfo)
                AppVersionInfo(versionName = name, versionCode = code)
            }.getOrElse {
                AppVersionInfo(
                    versionName = FALLBACK_VERSION_NAME,
                    versionCode = FALLBACK_VERSION_CODE
                )
            }
        }
    }
}
