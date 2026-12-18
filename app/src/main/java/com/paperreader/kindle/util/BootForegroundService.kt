package com.paperreader.kindle.util

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper

class BootForegroundService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var unlockReceiver: BroadcastReceiver? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        try {
            startForeground(
                BootStartupManager.BOOT_NOTIF_ID,
                BootStartupManager.buildHighPriorityBootNotification(this)
            )
        } catch (_: Throwable) {
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            startForeground(
                BootStartupManager.BOOT_NOTIF_ID,
                BootStartupManager.buildHighPriorityBootNotification(this)
            )
        } catch (_: Throwable) {
        }

        if (BootStartupManager.hasMainActivityEverResumedInProcess) {
            stopSelfCleanly()
            return START_NOT_STICKY
        }

        if (BootStartupManager.isScreenUnlockedAndInteractive(this)) {
            BootStartupManager.triggerBootLaunchSequence(this, "ForegroundService")
            scheduleAutoStop(12_000L)
        } else {
            registerUnlockWatcher()
            scheduleAutoStop(120_000L)
        }

        return START_NOT_STICKY
    }

    private fun registerUnlockWatcher() {
        if (unlockReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (BootStartupManager.isScreenUnlockedAndInteractive(this@BootForegroundService)) {
                    unregisterUnlockWatcher()
                    BootStartupManager.triggerBootLaunchSequence(
                        this@BootForegroundService,
                        "ForegroundUnlock"
                    )
                    scheduleAutoStop(10_000L)
                }
            }
        }
        unlockReceiver = receiver
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        try {
            registerReceiver(receiver, filter)
        } catch (_: Throwable) {
        }
    }

    private fun unregisterUnlockWatcher() {
        unlockReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (_: Throwable) {
            }
        }
        unlockReceiver = null
    }

    private fun scheduleAutoStop(delayMs: Long) {
        handler.postDelayed({ stopSelfCleanly() }, delayMs)
    }

    private fun stopSelfCleanly() {
        unregisterUnlockWatcher()
        handler.removeCallbacksAndMessages(null)
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
        stopSelf()
    }

    override fun onDestroy() {
        unregisterUnlockWatcher()
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    companion object {
        fun start(context: Context) {
            try {
                val intent = Intent(context, BootForegroundService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (_: Throwable) {
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, BootForegroundService::class.java))
            } catch (_: Throwable) {
            }
        }
    }
}
