package com.paperreader.kindle.util

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action !in BOOT_ACTIONS) return
        if (!BootStartupManager.isAutoStartOnBootEnabled(context)) return

        BootStartupManager.resetProcessBootFlagIfNotVisible()
        BootStartupManager.recordDiagnostic(context, "BootReceiver (${action.substringAfterLast('.')})")

        BootForegroundService.start(context)
        if (BootStartupManager.isScreenUnlockedAndInteractive(context)) {
            BootStartupManager.triggerBootLaunchSequence(context, "BootReceiver")
        }
    }

    companion object {
        private val BOOT_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            "com.huawei.intent.action.BOOT_COMPLETED",
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON"
        )
    }
}
