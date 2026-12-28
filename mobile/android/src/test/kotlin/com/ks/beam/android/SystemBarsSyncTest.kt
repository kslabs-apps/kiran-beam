package com.ks.beam.android

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SystemBarsSyncTest {
    @Test fun appDarkOnLightPhoneReappliesOnRotationAndFontScale() {
        val applied = mutableListOf<Boolean>()
        val posted = mutableListOf<() -> Unit>()
        val sync = SystemBarsSync(apply = { applied += it }, post = { posted += it })

        sync.onAppearanceChanged(true)
        assertEquals(listOf(true), applied)

        // Duplicate SideEffect with unchanged appearance is skipped.
        sync.onAppearanceChanged(true)
        assertEquals(listOf(true), applied)

        // Rotation / fontScale triggers onConfigurationChanged without calling onAppearanceChanged.
        sync.onConfigurationChanged()
        assertEquals(listOf(true, true), applied)
        assertEquals(1, posted.size)
        posted.removeAt(0).invoke()
        assertEquals(listOf(true, true, true), applied)
    }

    @Test fun appLightOnDarkPhoneReappliesOnRotationAndFontScale() {
        val applied = mutableListOf<Boolean>()
        val posted = mutableListOf<() -> Unit>()
        val sync = SystemBarsSync(apply = { applied += it }, post = { posted += it })

        sync.onAppearanceChanged(false)
        assertEquals(listOf(false), applied)

        sync.onAppearanceChanged(false)
        assertEquals(listOf(false), applied)

        sync.onConfigurationChanged()
        assertEquals(listOf(false, false), applied)
        assertEquals(1, posted.size)
        posted.removeAt(0).invoke()
        assertEquals(listOf(false, false, false), applied)
    }

    @Test fun systemThemeSwitchBeforePostedFrameUsesLatestDarkValue() {
        val applied = mutableListOf<Boolean>()
        val posted = mutableListOf<() -> Unit>()
        val sync = SystemBarsSync(apply = { applied += it }, post = { posted += it })

        sync.onAppearanceChanged(false)
        sync.onConfigurationChanged()
        assertEquals(listOf(false, false), applied)
        assertEquals(1, posted.size)

        // ThemeChoice.System switches Light -> Dark before the posted frame executes.
        sync.onAppearanceChanged(true)
        posted.removeAt(0).invoke()
        assertEquals(listOf(false, false, true, true), applied)
    }

    @Test fun configurationChangeBeforeFirstAppearanceDoesNothing() {
        val applied = mutableListOf<Boolean>()
        val posted = mutableListOf<() -> Unit>()
        val sync = SystemBarsSync(apply = { applied += it }, post = { posted += it })

        sync.onConfigurationChanged()
        assertTrue(applied.isEmpty())
        assertTrue(posted.isEmpty())
    }

    @Test fun mainActivityWiresOnConfigurationChangedToSystemBarsSync() {
        val root = generateSequence(File(".").absoluteFile) { it.parentFile }
            .first { File(it, "mobile/android/src/main/kotlin/com/ks/beam/android/MainActivity.kt").isFile }
        val src = File(root, "mobile/android/src/main/kotlin/com/ks/beam/android/MainActivity.kt").readText()
        assertTrue(src.contains("override fun onConfigurationChanged(newConfig: Configuration)"))
        assertTrue(src.contains("systemBars.onConfigurationChanged()"))
    }
}
