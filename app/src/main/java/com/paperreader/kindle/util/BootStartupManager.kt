package com.paperreader.kindle.util

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.paperreader.kindle.R
import com.paperreader.kindle.ui.MainActivity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object BootStartupManager {

    private const val PREFS = "paper_reader_boot_prefs"
    private const val KEY_AUTO_START_ON_BOOT = "auto_start_on_boot"
    private const val KEY_OPEN_LAST_BOOK_ON_BOOT = "open_last_book_on_boot"
    private const val KEY_LAST_DIAG = "last_boot_diagnostic"

    const val BOOT_CHANNEL_ID = "boot_autostart_high_channel"
    const val BOOT_NOTIF_ID = 4102
    const val EXTRA_FROM_BOOT = "extra_launched_from_boot"
    private const val HOME_ALIAS_CLASS = "com.paperreader.kindle.HomeLauncherAlias"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val RETRY_TOKEN = Any()

    @Volatile
    var activeAccessibilityService: AccessibilityService? = null

    @Volatile
    var isMainActivityCurrentlyResumed: Boolean = false
        private set

    @Volatile
    var hasMainActivityEverResumedInProcess: Boolean = false
        private set

    @Volatile
    var firstBootResumeUptimeMs: Long = 0L
        private set

    @Volatile
    private var launchSequenceInFlight: Boolean = false

    private var activeBridgeWindowManager: WindowManager? = null
    private var activeBridgeView: View? = null
    private var activeFullCoverWindowManager: WindowManager? = null
    private var activeFullCoverView: View? = null

    var onMainActivityFirstResumedCallback: (() -> Unit)? = null

    fun isAutoStartOnBootEnabled(context: Context): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_AUTO_START_ON_BOOT, true)
    }

    fun setAutoStartOnBootEnabled(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUTO_START_ON_BOOT, enabled)
            .apply()
    }

    fun isOpenLastBookOnBootEnabled(context: Context): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_OPEN_LAST_BOOK_ON_BOOT, false)
    }

    fun setOpenLastBookOnBootEnabled(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_OPEN_LAST_BOOK_ON_BOOT, enabled)
            .apply()
    }

    fun recordDiagnostic(context: Context, message: String) {
        try {
            val ts = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
            context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_LAST_DIAG, "[$ts] $message")
                .apply()
        } catch (_: Throwable) {
        }
    }

    fun getLastDiagnostic(context: Context): String {
        return try {
            context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_LAST_DIAG, "")
                .orEmpty()
        } catch (_: Throwable) {
            ""
        }
    }

    fun onMainActivityResumed(context: Context) {
        val wasFirst = !hasMainActivityEverResumedInProcess
        isMainActivityCurrentlyResumed = true
        hasMainActivityEverResumedInProcess = true
        if (wasFirst) {
            firstBootResumeUptimeMs = SystemClock.uptimeMillis()
        }
        launchSequenceInFlight = false
        mainHandler.removeCallbacksAndMessages(RETRY_TOKEN)
        removeOverlayViews()
        cancelBootNotification(context)
        BootForegroundService.stop(context)
        if (wasFirst) {
            recordDiagnostic(context, "E-Kitap Okuyucu ekranda açıldı")
            onMainActivityFirstResumedCallback?.invoke()
        }
    }

    fun onMainActivityPaused() {
        isMainActivityCurrentlyResumed = false
    }

    /** Called only when an explicit OS boot broadcast arrives (handles Huawei fast-boot hibernation). */
    fun resetProcessBootFlagIfNotVisible() {
        if (!isMainActivityCurrentlyResumed) {
            hasMainActivityEverResumedInProcess = false
            firstBootResumeUptimeMs = 0L
        }
    }

    fun isScreenUnlockedAndInteractive(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val interactive = pm?.isInteractive ?: true
        val locked = km?.isKeyguardLocked ?: false
        return interactive && !locked
    }

    fun homeAliasComponent(context: Context): ComponentName =
        ComponentName(context.packageName, HOME_ALIAS_CLASS)

    fun isHomeLauncherAliasEnabled(context: Context): Boolean {
        val state = context.packageManager.getComponentEnabledSetting(homeAliasComponent(context))
        return state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
    }

    fun setHomeLauncherAliasEnabled(context: Context, enabled: Boolean) {
        val newState = if (enabled) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }
        context.packageManager.setComponentEnabledSetting(
            homeAliasComponent(context),
            newState,
            PackageManager.DONT_KILL_APP
        )
    }

    fun isCurrentDefaultHomeApp(context: Context): Boolean {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val resolveInfo = context.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
        return resolveInfo?.activityInfo?.packageName == context.packageName
    }

    fun hasOverlayPermission(context: Context): Boolean = Settings.canDrawOverlays(context)

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    fun isBootAccessibilityServiceEnabled(context: Context): Boolean {
        val enabledServices = try {
            Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty()
        } catch (_: Exception) {
            ""
        }
        if (enabledServices.isBlank()) return false
        val full = "${context.packageName}/${BootAccessibilityService::class.java.name}"
        val short = "${context.packageName}/.util.BootAccessibilityService"
        return enabledServices.split(':').any {
            it.equals(full, ignoreCase = true) || it.equals(short, ignoreCase = true)
        }
    }

    fun buildOverlayPermissionIntent(context: Context): Intent =
        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))

    fun buildIgnoreBatteryOptimizationIntent(context: Context): Intent =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))

    fun openAccessibilitySettings(context: Context) {
        try {
            context.startActivity(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Exception) {
            context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    fun openHuaweiBatterySettings(context: Context) {
        val candidates = listOfNotNull(
            Intent(Intent.ACTION_POWER_USAGE_SUMMARY),
            context.packageManager.getLaunchIntentForPackage("com.huawei.systemmanager"),
            Intent(Settings.ACTION_SETTINGS)
        )
        for (intent in candidates) {
            try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                return
            } catch (_: Exception) {
            }
        }
    }

    fun buildMainLaunchIntent(context: Context): Intent {
        return Intent(context.applicationContext, MainActivity::class.java).apply {
            action = Intent.ACTION_MAIN
            addCategory(Intent.CATEGORY_LAUNCHER)
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            )
            putExtra(EXTRA_FROM_BOOT, true)
        }
    }

    /**
     * Resolves a safe WindowManager-capable context (never a ReceiverRestrictedContext).
     * Prefers activeAccessibilityService so TYPE_ACCESSIBILITY_OVERLAY is available.
     */
    private fun bestWindowContext(caller: Context): Context {
        activeAccessibilityService?.let { return it }
        if (caller is AccessibilityService || caller is Service) return caller
        return caller.applicationContext
    }

    /**
     * NOTE: Never skip based on isCurrentDefaultHomeApp()! On HUAWEI MatePad Paper (HMW-W09),
     * PackageManager resolves CATEGORY_HOME to our alias when enabled, yet Huawei's hardcoded
     * E-Ink desktop shell still launches its own Bookshelf UI on boot instead of CATEGORY_HOME.
     * Rely strictly on hasMainActivityEverResumedInProcess / isMainActivityCurrentlyResumed!
     */
    fun triggerBootLaunchSequence(callerContext: Context, source: String) {
        if (!isAutoStartOnBootEnabled(callerContext)) return
        if (hasMainActivityEverResumedInProcess || isMainActivityCurrentlyResumed) return

        mainHandler.post {
            if (hasMainActivityEverResumedInProcess || isMainActivityCurrentlyResumed) return@post
            val winCtx = bestWindowContext(callerContext)

            if (!isScreenUnlockedAndInteractive(winCtx)) {
                recordDiagnostic(winCtx, "$source: Kilit ekranı bekleniyor")
                return@post
            }

            // Ensure overlay bridge is attached with AccessibilityService if it just connected
            attachBridgeOverlayWindow(winCtx)

            if (launchSequenceInFlight) {
                fireDirectLaunchAttempt(winCtx)
                return@post
            }

            launchSequenceInFlight = true
            recordDiagnostic(winCtx, "$source: Otomatik başlatma tetiklendi")

            BootForegroundService.start(winCtx)
            fireDirectLaunchAttempt(winCtx)

            // Retry at +650ms & +1350ms in case Huawei's E-Ink Home Shell draws over us during boot
            mainHandler.postAtTime({
                if (!hasMainActivityEverResumedInProcess) {
                    val ctx = bestWindowContext(winCtx)
                    attachBridgeOverlayWindow(ctx)
                    fireDirectLaunchAttempt(ctx)
                }
            }, RETRY_TOKEN, SystemClock.uptimeMillis() + 650L)

            mainHandler.postAtTime({
                if (!hasMainActivityEverResumedInProcess) {
                    val ctx = bestWindowContext(winCtx)
                    attachBridgeOverlayWindow(ctx)
                    fireDirectLaunchAttempt(ctx)
                }
            }, RETRY_TOKEN, SystemClock.uptimeMillis() + 1350L)

            // Guaranteed Full-Screen Kindle E-Ink Cover fallback at +1950ms
            mainHandler.postAtTime({
                launchSequenceInFlight = false
                if (!hasMainActivityEverResumedInProcess) {
                    val ctx = bestWindowContext(winCtx)
                    recordDiagnostic(ctx, "$source: Tam ekran Kindle karşılama ekranı açıldı")
                    showFullScreenKindleCoverOverlay(ctx)
                } else {
                    removeOverlayViews()
                }
            }, RETRY_TOKEN, SystemClock.uptimeMillis() + 1950L)
        }
    }

    fun fireDirectLaunchAttempt(context: Context) {
        val appCtx = context.applicationContext
        val intent = buildMainLaunchIntent(appCtx)
        try {
            context.startActivity(intent)
        } catch (_: Throwable) {
            try {
                appCtx.startActivity(intent)
            } catch (_: Throwable) {
            }
        }
        try {
            val pi = PendingIntent.getActivity(
                appCtx,
                91,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            pi.send()
        } catch (_: Throwable) {
        }
    }

    private fun resolveOverlayWindowTypes(context: Context): List<Int> {
        val types = mutableListOf<Int>()
        if (context is AccessibilityService) {
            types.add(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
        }
        if (hasOverlayPermission(context)) {
            types.add(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        }
        return types
    }

    private fun attachBridgeOverlayWindow(context: Context) {
        if (activeBridgeView != null) return
        val types = resolveOverlayWindowTypes(context)
        if (types.isEmpty()) return

        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val pixelView = View(context).apply {
            setBackgroundColor(Color.argb(2, 255, 255, 255))
        }

        for (windowType in types) {
            try {
                val lp = WindowManager.LayoutParams(
                    2,
                    2,
                    windowType,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    x = 0
                    y = 0
                }
                wm.addView(pixelView, lp)
                activeBridgeWindowManager = wm
                activeBridgeView = pixelView
                return
            } catch (_: Throwable) {
            }
        }
    }

    private fun showFullScreenKindleCoverOverlay(context: Context) {
        if (activeFullCoverView != null || hasMainActivityEverResumedInProcess) return
        val types = resolveOverlayWindowTypes(context)
        if (types.isEmpty()) return

        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val density = context.resources.displayMetrics.density

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.WHITE)
            isClickable = true
            isFocusable = true
            setPadding(
                (36 * density).toInt(),
                (36 * density).toInt(),
                (36 * density).toInt(),
                (36 * density).toInt()
            )
        }

        val titleView = TextView(context).apply {
            text = context.getString(R.string.app_name)
            typeface = Typeface.create("serif", Typeface.BOLD)
            setTextColor(Color.BLACK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f)
            gravity = Gravity.CENTER
        }

        val divider = View(context).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = LinearLayout.LayoutParams((120 * density).toInt(), (2 * density).toInt()).apply {
                topMargin = (18 * density).toInt()
                bottomMargin = (22 * density).toInt()
            }
        }

        val subtitleView = TextView(context).apply {
            text = LocaleHelper.t(context, "Kitaplığınız hazır", "Your library is ready", "您的书库已就绪")
            typeface = Typeface.SERIF
            setTextColor(Color.DKGRAY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            gravity = Gravity.CENTER
        }

        val btnDrawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(Color.BLACK)
            cornerRadius = 4f * density
        }

        val actionBtn = TextView(context).apply {
            text = LocaleHelper.t(context, "Okumaya Başlamak İçin Dokunun", "Tap to Start Reading", "点击开始阅读")
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER
            background = btnDrawable
            setPadding(
                (28 * density).toInt(),
                (14 * density).toInt(),
                (28 * density).toInt(),
                (14 * density).toInt()
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (28 * density).toInt()
            }
        }

        container.addView(titleView)
        container.addView(divider)
        container.addView(subtitleView)
        container.addView(actionBtn)

        val openClick = View.OnClickListener {
            fireDirectLaunchAttempt(context)
            removeOverlayViews()
        }
        container.setOnClickListener(openClick)
        actionBtn.setOnClickListener(openClick)

        for (windowType in types) {
            try {
                val lp = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    windowType,
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                    PixelFormat.OPAQUE
                ).apply {
                    gravity = Gravity.CENTER
                }
                wm.addView(container, lp)
                activeFullCoverWindowManager = wm
                activeFullCoverView = container
                return
            } catch (_: Throwable) {
            }
        }
    }

    fun removeOverlayViews() {
        activeBridgeView?.let { v ->
            try {
                activeBridgeWindowManager?.removeViewImmediate(v)
            } catch (_: Throwable) {
                try {
                    activeBridgeWindowManager?.removeView(v)
                } catch (_: Throwable) {
                }
            }
        }
        activeBridgeView = null
        activeBridgeWindowManager = null

        activeFullCoverView?.let { v ->
            try {
                activeFullCoverWindowManager?.removeViewImmediate(v)
            } catch (_: Throwable) {
                try {
                    activeFullCoverWindowManager?.removeView(v)
                } catch (_: Throwable) {
                }
            }
        }
        activeFullCoverView = null
        activeFullCoverWindowManager = null
    }

    fun buildHighPriorityBootNotification(context: Context): Notification {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm != null) {
            val channel = NotificationChannel(
                BOOT_CHANNEL_ID,
                LocaleHelper.t(context, "Açılışta Otomatik Başlatma", "Boot Auto-start", "开机自动启动"),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = LocaleHelper.t(context, "Cihaz açıldığında E-Kitap Okuyucu uygulamasını başlatır", "Launches E-Book Reader when the device powers on", "在设备开机时启动电子书阅读器")
                setSound(null, null)
                enableVibration(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(channel)
        }

        val launchIntent = buildMainLaunchIntent(context)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val pi = PendingIntent.getActivity(context.applicationContext, 92, launchIntent, flags)

        return NotificationCompat.Builder(context, BOOT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_app_logo)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(LocaleHelper.t(context, "E-Kitap Okuyucu başlatılıyor…", "Starting E-Book Reader…", "正在启动电子书阅读器…"))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setOngoing(false)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .setFullScreenIntent(pi, true)
            .build()
    }

    fun cancelBootNotification(context: Context) {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.cancel(BOOT_NOTIF_ID)
        } catch (_: Throwable) {
        }
    }
}
