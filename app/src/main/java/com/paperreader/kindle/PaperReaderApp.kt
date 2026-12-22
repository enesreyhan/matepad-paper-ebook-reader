package com.paperreader.kindle

import android.app.Activity
import android.app.Application
import android.os.Bundle
import com.paperreader.kindle.ui.KindleQuickShadeHelper

/**
 * Android applies brightness per window, so a screen that does not set it falls back
 * to the tablet's own level. Apply the reader's level to every screen as it opens.
 */
class PaperReaderApp : Application() {

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            // Set before the window is first shown, so it never flashes dark
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) =
                KindleQuickShadeHelper.applySavedBrightness(activity)

            // Pick up a level changed on another screen
            override fun onActivityResumed(activity: Activity) =
                KindleQuickShadeHelper.applySavedBrightness(activity)

            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }
}
