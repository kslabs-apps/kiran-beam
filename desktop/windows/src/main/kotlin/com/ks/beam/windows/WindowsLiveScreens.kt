package com.ks.beam.windows

import com.ks.beam.desktop.live.NativeLiveScreens

/** "Show on the TV" on Windows (`src/main/native`). Windows asks for no permission; its own border is off where it may be. */
class WindowsLiveScreens : NativeLiveScreens() {
    /** Windows' own "Cast" panel (Win+K): Miracast to the TV's built-in receiver. An own screen would need a display driver. */
    override val connectSecondScreen: () -> Unit = {
        runCatching { ProcessBuilder("explorer.exe", "ms-settings-connectabledevices:devicediscovery").start() }
    }
    override fun openPermissionSettings() {}
    override fun keepAwake() = keepAwake(display = true)
    override fun deviceName(): String = System.getenv("COMPUTERNAME")?.takeIf { it.isNotBlank() } ?: "Windows"
}
