package com.ks.beam.desktop

import com.ks.beam.ui.SettingsStore
import com.ks.beam.update.createBeamUpdates
import com.ks.utility.appupdate.DesktopInstaller
import com.ks.utility.appupdate.UpdatePlatform
import com.ks.utility.appupdate.ui.DesktopUpdateInstall
import com.ks.utility.appupdate.ui.SharedAppUpdates
import java.io.File

/** The running version: the packaged app and `run` pass it as -Dks.beam.version (from the git tag). */
internal fun desktopAppVersion(): String = System.getProperty("ks.beam.version")?.takeIf { it.isNotBlank() } ?: "0.0.0"

internal const val BEAM_BUNDLE_ID = "com.ks.beam"

/** Keeps the existing download folder names so upgrades reuse the same cache path. */
internal fun desktopUpdateDownloadDir(
    windows: Boolean = System.getProperty("os.name").startsWith("Windows"),
    localAppData: String? = System.getenv("LOCALAPPDATA"),
    userHome: String = System.getProperty("user.home"),
): File {
    val base = if (windows) {
        File(localAppData?.takeIf { it.isNotBlank() } ?: userHome, "KS Beam")
    } else {
        File(userHome, "Library/Caches/$BEAM_BUNDLE_ID")
    }
    return File(base, "update")
}

/** The Mac or Windows updater using KS Core `0.39.0`'s shared updater; null elsewhere. */
internal fun desktopUpdater(
    settings: SettingsStore,
    beforeQuit: () -> Unit,
    isBusy: () -> Boolean = { false },
): SharedAppUpdates? {
    val platform = UpdatePlatform.current() ?: return null
    val version = desktopAppVersion()
    val install = DesktopUpdateInstall(
        bundleId = BEAM_BUNDLE_ID,
        currentVersion = version,
        dir = desktopUpdateDownloadDir(),
        installer = DesktopInstaller("Kiran Beam", beforeQuit),
    )
    return createBeamUpdates(
        platform = platform,
        currentVersion = version,
        settings = settings,
        install = install,
        isBusy = isBusy,
    )
}
