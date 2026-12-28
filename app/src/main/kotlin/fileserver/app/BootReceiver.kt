package fileserver.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Starts the server after the device boots, and again after an app update has stopped it.
 * Android sends BOOT_COMPLETED after the first unlock, when the files become readable.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val settings = SettingsStore.get(context).settings.value
        if (settings.startAtBoot && settings.users.isNotEmpty()) ServerService.start(context)
    }
}
