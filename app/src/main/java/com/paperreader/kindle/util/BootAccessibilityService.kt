package com.paperreader.kindle.util

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast

class BootAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var unlockReceiver: BroadcastReceiver? = null
    private var pollTicks = 0
    private var reassertedOverLateLauncher = false

    private val bootUnlockPollRunnable = object : Runnable {
        override fun run() {
            if (!BootStartupManager.isAutoStartOnBootEnabled(this@BootAccessibilityService)) {
                quietAccessibilityEvents()
                return
            }
            if (BootStartupManager.hasMainActivityEverResumedInProcess) {
                unregisterUnlockReceiver()
                // Keep watching for 7s after initial boot open in case Huawei's heavy stock launcher finishes late
                val elapsedSinceOpen = SystemClock.uptimeMillis() - BootStartupManager.firstBootResumeUptimeMs
                if (elapsedSinceOpen > 7_500L) {
                    quietAccessibilityEvents()
                    return
                }
                mainHandler.postDelayed(this, 1_500L)
                return
            }
            if (BootStartupManager.isScreenUnlockedAndInteractive(this@BootAccessibilityService)) {
                BootStartupManager.triggerBootLaunchSequence(
                    this@BootAccessibilityService,
                    "AccessibilityPoll"
                )
            }
            if (++pollTicks < 90) {
                mainHandler.postDelayed(this, 1_000L)
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        try {
            BootStartupManager.activeAccessibilityService = this
            BootStartupManager.onMainActivityFirstResumedCallback = {
                unregisterUnlockReceiver()
                mainHandler.postDelayed({ quietAccessibilityEvents() }, 8_000L)
            }

            if (!BootStartupManager.isAutoStartOnBootEnabled(this)) {
                quietAccessibilityEvents()
                return
            }

            // If MainActivity was already opened in this OS process, the user just enabled
            // the toggle in Accessibility Settings — show confirmation without leaving Settings.
            if (BootStartupManager.hasMainActivityEverResumedInProcess) {
                quietAccessibilityEvents()
                Toast.makeText(
                    this,
                    LocaleHelper.t(this, "✓ E-Kitap Okuyucu Açılış Servisi etkin! Cihaz her açıldığında otomatik başlayacak.", "✓ E-Book Reader Boot Service is active! It will launch automatically on every power-on.", "✓ 开机服务已启用！设备每次开机都将自动启动阅读器。"),
                    Toast.LENGTH_LONG
                ).show()
                return
            }

            BootStartupManager.recordDiagnostic(this, "AccessibilityService bağlandı")
            registerUnlockReceiver()

            pollTicks = 0
            mainHandler.postDelayed(bootUnlockPollRunnable, 300L)
        } catch (_: Throwable) {
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        try {
            if (!BootStartupManager.isAutoStartOnBootEnabled(this)) {
                quietAccessibilityEvents()
                return
            }

            val pkg = event?.packageName?.toString().orEmpty()
            if (pkg.isEmpty() || pkg == packageName) return

            if (!BootStartupManager.hasMainActivityEverResumedInProcess) {
                if (BootStartupManager.isScreenUnlockedAndInteractive(this)) {
                    BootStartupManager.triggerBootLaunchSequence(
                        this@BootAccessibilityService,
                        "WindowReady($pkg)"
                    )
                }
                return
            }

            // Within 7.5s of boot open, if Huawei's stock launcher draws late on top of us, snap back once
            val sinceFirstOpen = SystemClock.uptimeMillis() - BootStartupManager.firstBootResumeUptimeMs
            if (sinceFirstOpen in 1..7_500L && !reassertedOverLateLauncher && !BootStartupManager.isMainActivityCurrentlyResumed) {
                val isHuaweiHome = pkg.contains("launcher", ignoreCase = true) ||
                    pkg.contains("home", ignoreCase = true) ||
                    pkg.contains("intelligent", ignoreCase = true)
                if (isHuaweiHome) {
                    reassertedOverLateLauncher = true
                    BootStartupManager.fireDirectLaunchAttempt(this)
                }
            } else if (sinceFirstOpen > 7_500L) {
                quietAccessibilityEvents()
            }
        } catch (_: Throwable) {
        }
    }

    private fun registerUnlockReceiver() {
        if (unlockReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (BootStartupManager.hasMainActivityEverResumedInProcess) {
                    unregisterUnlockReceiver()
                    return
                }
                if (BootStartupManager.isScreenUnlockedAndInteractive(this@BootAccessibilityService)) {
                    BootStartupManager.triggerBootLaunchSequence(
                        this@BootAccessibilityService,
                        "AccessibilityUnlock"
                    )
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

    private fun unregisterUnlockReceiver() {
        unlockReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (_: Throwable) {
            }
        }
        unlockReceiver = null
    }

    private fun quietAccessibilityEvents() {
        try {
            val info = serviceInfo
            if (info != null && info.eventTypes != 0) {
                info.eventTypes = 0
                serviceInfo = info
            }
        } catch (_: Throwable) {
        }
    }

    override fun onInterrupt() {
        // Intentionally empty.
    }

    override fun onDestroy() {
        if (BootStartupManager.activeAccessibilityService === this) {
            BootStartupManager.activeAccessibilityService = null
        }
        unregisterUnlockReceiver()
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
