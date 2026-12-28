package com.ks.beam.android

import android.app.Activity
import com.ks.beam.ui.SettingsStore
import com.ks.beam.update.createBeamUpdates
import com.ks.utility.appupdate.UpdatePlatform
import com.ks.utility.appupdate.ui.AndroidUpdateInstall
import com.ks.utility.appupdate.ui.SharedAppUpdates

/**
 * The shared KS Core `0.39.0` updater for one of Kiran Beam's two Android apps: the phone app asks
 * for [UpdatePlatform.ANDROID], the TV app ([tv]) for [UpdatePlatform.GOOGLE_TV], so neither
 * installs the other. `AndroidUpdateInstall` tracks foreground/background lifecycle automatically.
 */
fun androidUpdater(
    activity: Activity,
    settings: SettingsStore,
    tv: Boolean,
    isBusy: () -> Boolean = { false },
): SharedAppUpdates {
    val platform = if (tv) UpdatePlatform.GOOGLE_TV else UpdatePlatform.ANDROID
    val version = runCatching { activity.packageManager.getPackageInfo(activity.packageName, 0).versionName }.getOrNull() ?: "0.0.0"
    val install = AndroidUpdateInstall(activity).apply { attach(activity) }
    return createBeamUpdates(
        platform = platform,
        currentVersion = version,
        settings = settings,
        install = install,
        isBusy = isBusy,
    )
}
