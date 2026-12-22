package com.paperreader.kindle.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.os.BatteryManager
import android.provider.Settings
import android.view.View
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.paperreader.kindle.R
import com.paperreader.kindle.model.ReaderSettings
import com.paperreader.kindle.util.LocaleHelper
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Controller for the Kindle Paperwhite pull-down Quick Actions Shade
 * (Wi-Fi/Airplane, Bluetooth, Dark Mode, Sync, All Settings, Brightness & Warmth).
 */
object KindleQuickShadeHelper {

    fun bind(
        activity: Activity,
        overlayRoot: View,
        onDarkModeToggled: (ReaderSettings) -> Unit,
        onSyncRequested: () -> Unit,
        onAllSettingsRequested: () -> Unit
    ) {
        val backdrop = overlayRoot.findViewById<View>(R.id.quickShadeBackdrop)
        val closeHandle = overlayRoot.findViewById<View>(R.id.qsCloseHandle)
        val btnWifi = overlayRoot.findViewById<View>(R.id.qsBtnWifi)
        val btnBt = overlayRoot.findViewById<View>(R.id.qsBtnBluetooth)
        val btnDark = overlayRoot.findViewById<View>(R.id.qsBtnDarkMode)
        val btnSync = overlayRoot.findViewById<View>(R.id.qsBtnSync)
        val btnAllSettings = overlayRoot.findViewById<View>(R.id.qsBtnAllSettings)

        val brightSeek = overlayRoot.findViewById<SeekBar>(R.id.qsBrightnessSeek)
        val brightVal = overlayRoot.findViewById<TextView>(R.id.qsBrightnessVal)
        val brightMinus = overlayRoot.findViewById<View>(R.id.qsBrightnessMinus)
        val brightPlus = overlayRoot.findViewById<View>(R.id.qsBrightnessPlus)

        val warmthSeek = overlayRoot.findViewById<SeekBar>(R.id.qsWarmthSeek)
        val warmthVal = overlayRoot.findViewById<TextView>(R.id.qsWarmthVal)
        val warmthMinus = overlayRoot.findViewById<View>(R.id.qsWarmthMinus)
        val warmthPlus = overlayRoot.findViewById<View>(R.id.qsWarmthPlus)
        val refreshSchedule = overlayRoot.findViewById<TextView>(R.id.qsRefreshSchedule)

        val hide = View.OnClickListener { overlayRoot.visibility = View.GONE }
        backdrop.setOnClickListener(hide)
        closeHandle.setOnClickListener(hide)

        btnWifi.setOnClickListener {
            overlayRoot.visibility = View.GONE
            runCatching { activity.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) }
                .onFailure { runCatching { activity.startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS)) } }
        }

        btnBt.setOnClickListener {
            overlayRoot.visibility = View.GONE
            runCatching { activity.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
                .onFailure { runCatching { activity.startActivity(Intent(Settings.ACTION_SETTINGS)) } }
        }

        btnDark.setOnClickListener {
            val cur = ReaderSettings.load(activity)
            val nextTheme = if (cur.theme == ReaderSettings.THEME_DARK) {
                if (ReaderSettings.getWarmthLevel(activity) >= 8) ReaderSettings.THEME_WARM else ReaderSettings.THEME_LIGHT
            } else {
                ReaderSettings.THEME_DARK
            }
            val updated = cur.copy(theme = nextTheme)
            ReaderSettings.save(activity, updated)
            refreshShadeUi(activity, overlayRoot)
            onDarkModeToggled(updated)
        }

        btnSync.setOnClickListener {
            overlayRoot.visibility = View.GONE
            onSyncRequested()
        }

        btnAllSettings.setOnClickListener {
            overlayRoot.visibility = View.GONE
            onAllSettingsRequested()
        }

        fun applyBrightness(level: Int) {
            val clamped = level.coerceIn(0, 24)
            ReaderSettings.setBrightnessLevel(activity, clamped)
            brightSeek.progress = clamped
            brightVal.text = "$clamped"
            applyWindowBrightness(activity, clamped)
        }

        brightSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) applyBrightness(progress)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
        brightMinus.setOnClickListener { applyBrightness(brightSeek.progress - 1) }
        brightPlus.setOnClickListener { applyBrightness(brightSeek.progress + 1) }

        fun applyWarmth(level: Int) {
            val clamped = level.coerceIn(0, 24)
            ReaderSettings.setWarmthLevel(activity, clamped)
            warmthSeek.progress = clamped
            warmthVal.text = "$clamped"
            val cur = ReaderSettings.load(activity)
            if (cur.theme != ReaderSettings.THEME_DARK) {
                val targetTheme = if (clamped >= 8) ReaderSettings.THEME_WARM else ReaderSettings.THEME_LIGHT
                if (cur.theme != targetTheme) {
                    val updated = cur.copy(theme = targetTheme)
                    ReaderSettings.save(activity, updated)
                    onDarkModeToggled(updated)
                }
            }
        }

        warmthSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) applyWarmth(progress)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
        warmthMinus.setOnClickListener { applyWarmth(warmthSeek.progress - 1) }
        warmthPlus.setOnClickListener { applyWarmth(warmthSeek.progress + 1) }

        refreshSchedule.setOnClickListener {
            val cur = ReaderSettings.load(activity)
            val next = when (cur.pageRefreshEvery) {
                0 -> 5
                5 -> 1
                else -> 0
            }
            val updated = cur.copy(pageRefreshEvery = next)
            ReaderSettings.save(activity, updated)
            refreshShadeUi(activity, overlayRoot)
            onDarkModeToggled(updated)
        }
    }

    fun applySavedBrightness(activity: Activity) {
        applyWindowBrightness(activity, ReaderSettings.getBrightnessLevel(activity))
    }

    fun show(activity: Activity, overlayRoot: View) {
        refreshShadeUi(activity, overlayRoot)
        overlayRoot.visibility = View.VISIBLE
    }

    fun refreshShadeUi(activity: Activity, overlayRoot: View) {
        val tr = { trText: String, enText: String -> LocaleHelper.t(activity, trText, enText) }
        val settings = ReaderSettings.load(activity)
        val owner = ReaderSettings.getOwnerInfo(activity)

        val deviceTitle = if (owner.isNotBlank()) {
            owner
        } else {
            tr("E-Kitap Okuyucu", "My Kindle Reader")
        }
        overlayRoot.findViewById<TextView>(R.id.qsDeviceName).text = deviceTitle

        val locale = if (LocaleHelper.isEnglish(activity)) Locale.ENGLISH else Locale("tr", "TR")
        val fmt = SimpleDateFormat("HH:mm • MMM d, yyyy", locale)
        overlayRoot.findViewById<TextView>(R.id.qsDateTime).text = fmt.format(Date())
        overlayRoot.findViewById<TextView>(R.id.qsBatteryText).text = "${readBatteryPct(activity)}% ▭"

        overlayRoot.findViewById<TextView>(R.id.qsLabelWifi).text = tr("Wi-Fi", "Wi-Fi")
        overlayRoot.findViewById<TextView>(R.id.qsLabelBluetooth).text = "Bluetooth"
        overlayRoot.findViewById<TextView>(R.id.qsLabelDarkMode).text = tr("Koyu Mod", "Dark Mode")
        overlayRoot.findViewById<TextView>(R.id.qsLabelSync).text = tr("Senkronize", "Sync")
        overlayRoot.findViewById<TextView>(R.id.qsLabelAllSettings).text = tr("Tüm Ayarlar", "All Settings")

        overlayRoot.findViewById<TextView>(R.id.qsBrightnessTitle).text = tr("Parlaklık", "Brightness")
        overlayRoot.findViewById<TextView>(R.id.qsWarmthTitle).text = tr("Sıcak Işık", "Warmth")

        val isDark = settings.theme == ReaderSettings.THEME_DARK
        val darkIcon = overlayRoot.findViewById<TextView>(R.id.qsIconDarkMode)
        darkIcon.setBackgroundResource(
            if (isDark) R.drawable.bg_kindle_circle_btn_active else R.drawable.bg_kindle_circle_btn
        )
        darkIcon.setTextColor(if (isDark) Color.WHITE else Color.BLACK)

        val bright = ReaderSettings.getBrightnessLevel(activity)
        overlayRoot.findViewById<SeekBar>(R.id.qsBrightnessSeek).progress = bright
        overlayRoot.findViewById<TextView>(R.id.qsBrightnessVal).text = "$bright"

        val warmth = ReaderSettings.getWarmthLevel(activity)
        overlayRoot.findViewById<SeekBar>(R.id.qsWarmthSeek).progress = warmth
        overlayRoot.findViewById<TextView>(R.id.qsWarmthVal).text = "$warmth"

        val refreshText = when (settings.pageRefreshEvery) {
            1 -> tr("Yenileme : her sayfa  ›", "Refresh : every page  ›")
            5 -> tr("Yenileme : 5 sayfa  ›", "Refresh : 5 pages  ›")
            else -> tr("Yenileme : kapalı  ›", "Refresh : off  ›")
        }
        overlayRoot.findViewById<TextView>(R.id.qsRefreshSchedule).text = refreshText
    }

    private fun applyWindowBrightness(activity: Activity, level: Int) {
        val lp = activity.window.attributes
        lp.screenBrightness = if (level <= 0) 0.02f else (level / 24f).coerceIn(0.05f, 1.0f)
        activity.window.attributes = lp
    }

    private fun readBatteryPct(context: Context): Int {
        return try {
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            val cap = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
            if (cap in 1..100) return cap
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            if (level >= 0 && scale > 0) ((level * 100f) / scale).toInt() else 100
        } catch (_: Exception) {
            100
        }
    }
}
