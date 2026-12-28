package com.ks.beam.android

/**
 * Keeps Android system-bar icon appearance aligned with the app's effective theme across
 * configuration changes (`configChanges` keeps [MainActivity] alive, so Android can reset
 * system-bar appearance back to the default style from `enableEdgeToEdge()`).
 */
internal class SystemBarsSync(
    private val apply: (Boolean) -> Unit,
    private val post: (() -> Unit) -> Unit = {},
) {
    var lastDark: Boolean? = null
        private set

    fun onAppearanceChanged(dark: Boolean) {
        if (lastDark == dark) return
        lastDark = dark
        apply(dark)
    }

    fun onConfigurationChanged() {
        val dark = lastDark ?: return
        apply(dark)
        // Re-apply on the next frame too, reading the latest lastDark so a concurrent
        // ThemeChoice.System update is never overwritten by a stale value.
        post { lastDark?.let(apply) }
    }
}
