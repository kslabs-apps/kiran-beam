package com.ks.beam.mac

import com.ks.beam.desktop.live.NativeLiveScreens
import java.util.concurrent.TimeUnit

/** "Show on the TV" on macOS (`src/main/native`). */
class MacLiveScreens : NativeLiveScreens() {
    override fun openPermissionSettings() {
        runCatching { ProcessBuilder("open", "x-apple.systempreferences:com.apple.preference.security?Privacy_ScreenCapture").start() }
    }

    override fun keepAwake() = keepAwake("Kiran Beam is showing this screen on a TV", display = true)

    /** The Mac's name from System Settings > General > About. */
    override fun deviceName(): String = runCatching {
        val process = ProcessBuilder("scutil", "--get", "ComputerName").start()
        val text = process.inputStream.bufferedReader().readText().trim()
        process.waitFor(2, TimeUnit.SECONDS)
        text
    }.getOrNull()?.takeIf { it.isNotEmpty() } ?: "Mac"
}
