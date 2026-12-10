package dev.droiddev.adb

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings

object GlobalSettings {
    fun read(context: Context, name: String): String? {
        val uri = Uri.withAppendedPath(Settings.Global.CONTENT_URI, name)
        context.contentResolver.query(uri, arrayOf(Settings.NameValueTable.VALUE), null, null, null)?.use { cursor ->
            return if (cursor.moveToFirst()) cursor.getString(0) else null
        }
        return Settings.Global.getString(context.contentResolver, name)
    }

    fun isOn(context: Context, name: String): Boolean =
        runCatching { read(context, name)?.trim() == "1" }.getOrDefault(false)

    fun developerOptionsOn(context: Context): Boolean = isOn(context, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED)

    fun wirelessDebuggingOn(context: Context): Boolean = isOn(context, "adb_wifi_enabled")

    fun canWriteSecureSettings(context: Context) =
        context.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    /**
     * True when it was off and is now on. Needs WRITE_SECURE_SETTINGS, which pairing grants; Android
     * turns Wireless debugging off after a reboot or on another network, and turns it on again only
     * on a network the user allowed before.
     */
    fun turnOnWirelessDebugging(context: Context): Boolean {
        if (wirelessDebuggingOn(context) || !canWriteSecureSettings(context)) return false
        return runCatching { Settings.Global.putInt(context.contentResolver, "adb_wifi_enabled", 1) }.getOrDefault(false)
    }
}
