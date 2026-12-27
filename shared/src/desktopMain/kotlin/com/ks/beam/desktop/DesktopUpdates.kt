package com.ks.beam.desktop

import com.ks.beam.ui.SettingsStore
import com.ks.beam.update.GitHubUpdater
import com.ks.beam.update.OpenedOn
import com.ks.beam.update.SignedSums
import com.ks.beam.update.UpdateInstaller
import com.ks.beam.update.UpdateRefused
import com.ks.utility.appupdate.DesktopInstaller
import com.ks.utility.appupdate.UpdatePlatform
import java.io.File

/** The running version: the packaged app and `run` pass it as -Dks.beam.version (from the git tag). */
internal fun desktopAppVersion(): String = System.getProperty("ks.beam.version")?.takeIf { it.isNotBlank() } ?: "0.0.0"

/**
 * Where updates are downloaded, and ks-utility's desktop installer
 * ([DesktopInstaller.install]): the release's signature and the file's checksum are checked first, and
 * an update that fails is refused with nothing opened (BM-012). Then Windows starts the .msi and
 * quits; the Mac app replaces itself and opens again, or, where it cannot, opens the .dmg and quits
 * 6 s later so Finder can replace it. A running cast is stopped on the TV first (`beforeQuit`).
 * [trust] and [installer] are given by tests only.
 */
internal class BeamDesktopInstaller(
    private val installer: DesktopInstaller,
    private val trust: DesktopInstaller.Trust,
) : UpdateInstaller {
    constructor(version: String, beforeQuit: () -> Unit) :
        this(DesktopInstaller("Kiran Beam", beforeQuit), DesktopInstaller.Trust(BUNDLE_ID, version))

    private val windows = System.getProperty("os.name").startsWith("Windows")

    override fun downloadDir(): File {
        val base = if (windows) {
            // Keep the existing folder name so upgrades reuse the same cache path.
            File(System.getenv("LOCALAPPDATA") ?: System.getProperty("user.home"), "KS Beam")
        } else {
            File(System.getProperty("user.home"), "Library/Caches/com.ks.beam")
        }
        return File(base, "update")
    }

    /** Never: `DesktopInstaller.open` checks nothing. */
    override fun open(file: File): OpenedOn = throw UpdateRefused("not checked")

    override fun install(file: File, signed: SignedSums): OpenedOn {
        val result = try {
            // The person asked for this version, also when it was rolled back before.
            installer.install(file, signed.sums, signed.signature, trust, retryFailed = true)
        } catch (e: DesktopInstaller.RefusedException) {
            throw UpdateRefused(e.reason.name)
        }
        return when (result) {
            DesktopInstaller.Installation.Installing -> OpenedOn.MacInstalling
            is DesktopInstaller.Installation.Handed -> when (result.how) {
                DesktopInstaller.Opened.MAC -> OpenedOn.Mac
                DesktopInstaller.Opened.WINDOWS -> OpenedOn.Windows
            }
        }
    }

    companion object {
        /** `bundleID` in desktop/mac/build.gradle.kts: an update that is another app is refused. */
        const val BUNDLE_ID = "com.ks.beam"
    }
}

/** The Mac or Windows updater (the .dmg for Apple silicon, the .msi for x64); null elsewhere. */
internal fun desktopUpdater(settings: SettingsStore, beforeQuit: () -> Unit): GitHubUpdater? {
    val platform = UpdatePlatform.current() ?: return null
    return GitHubUpdater(desktopAppVersion(), platform, settings, BeamDesktopInstaller(desktopAppVersion(), beforeQuit)).also { it.start() }
}
