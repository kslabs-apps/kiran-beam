package com.ks.beam.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.ks.beam.core.MediaSource
import com.ks.beam.core.RendererFinder
import com.ks.beam.core.SsdpDiscovery
import com.ks.beam.update.BeamUpdateConfig
import com.ks.utility.appupdate.ui.AppUpdates
import com.ks.utility.appupdate.ui.UpdateNews
import com.ks.utility.appupdate.ui.UpdateStep
import com.ks.utility.appupdate.ui.UpdatesState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Permanent Settings & responsive UI matrix for Kiran Beam (phones, Pixel 11, Lenovo Idea Tab Pro,
 * desktop, and 43"+ TV 960x540 dp layout) across EN + HI, Light + Dark, font scale 1.0 + 1.3.
 * Set `KS_BEAM_SHOTS=<dir>` to save screenshots.
 */
@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class SettingsAndResponsiveTest {
    private val draws = !System.getProperty("os.name").startsWith("Linux")
    private val shotsDir = System.getenv("KS_BEAM_SHOTS")?.takeIf { it.isNotBlank() }?.let(::File)

    private class FakeUpdates(
        initial: UpdatesState = UpdatesState(
            version = "1.9.1",
            automatic = true,
            news = UpdateNews("1.9.2", listOf("Faster startup", "Bug fixes")),
            step = UpdateStep.UpToDate,
        ),
    ) : AppUpdates {
        private val flow = MutableStateFlow(initial)
        override val state: StateFlow<UpdatesState> = flow
        override fun setAutomatic(on: Boolean) { flow.value = flow.value.copy(automatic = on) }
        override fun checkNow() { flow.value = flow.value.copy(step = UpdateStep.UpToDate) }
        override fun showPopup() { flow.value = flow.value.copy(popup = true) }
        override fun notNow() { flow.value = flow.value.copy(popup = false) }
        override fun install() {}
        override fun openInstallSettings() {}
        override fun openReleaseNotes() {}
        override fun dismissRolledBack() { flow.value = flow.value.copy(rolledBack = null) }
    }

    private class TestPlatform(
        override val updater: AppUpdates? = FakeUpdates(),
        override val appVersion: String = "1.9.1",
    ) : BeamPlatform {
        private val data = mutableMapOf<String, String>()
        override val settings = object : SettingsStore {
            override fun getString(key: String) = data[key]
            override fun putString(key: String, value: String) { data[key] = value }
            override fun remove(key: String) { data.remove(key) }
        }
        override val systemLanguages = listOf("en")
        override suspend fun pickMedia(): MediaSource? = null
        @Composable override fun ProvideLanguage(language: String, content: @Composable () -> Unit) {
            remember(language) { Locale.setDefault(Locale.forLanguageTag(language)) }
            key(language) { content() }
        }
    }

    private data class Viewport(val name: String, val widthDp: Int, val heightDp: Int)

    private val viewports = listOf(
        Viewport("phone-360x640", 360, 640),
        Viewport("phone-360x800", 360, 800),
        Viewport("phone-393x852", 393, 852),
        Viewport("phone-412x915", 412, 915),
        Viewport("pixel11-411x923", 411, 923),
        Viewport("tab-865x1385", 865, 1385),
        Viewport("desktop-560x680", 560, 680),
        Viewport("tv-960x540", 960, 540),
    )

    private fun checkScene(
        label: String,
        vp: Viewport,
        fontScale: Float,
        shotName: String? = null,
        content: @Composable () -> Unit,
    ) {
        val density = 2f
        val scene = ImageComposeScene(vp.widthDp * 2, vp.heightDp * 2, Density(density, fontScale), content = content)
        try {
            var t = 0L
            repeat(6) { t += 50_000_000; scene.render(t) }
            val surface = scene.render(t)
            if (shotName != null && shotsDir != null) {
                shotsDir.mkdirs()
                File(shotsDir, "$shotName.png").writeBytes(surface.encodeToData(EncodedImageFormat.PNG)!!.bytes)
            }
            val nodes = mutableListOf<SemanticsNode>()
            fun collect(n: SemanticsNode) { nodes += n; n.children.forEach(::collect) }
            scene.semanticsOwners.forEach { collect(it.rootSemanticsNode) }

            val maxX = vp.widthDp * density + 2f
            for (n in nodes) {
                val isInteractive = SemanticsActions.OnClick in n.config ||
                    n.config.getOrNull(SemanticsProperties.Role) in listOf(Role.Button, Role.RadioButton, Role.Switch)
                if (!isInteractive) continue
                val b = n.boundsInRoot
                if (b.width <= 0f || b.height <= 0f) continue
                // `n.size` is the unclipped layout height (so scrolled-viewport edges don't false-fail).
                val heightDp = n.size.height / density
                assertTrue(
                    heightDp >= 47.5f,
                    "$label (${vp.name}, fs=$fontScale): interactive target too small (${heightDp}dp): ${n.config.getOrNull(SemanticsProperties.Text)}",
                )
                assertTrue(
                    b.left >= -2f && b.right <= maxX,
                    "$label (${vp.name}, fs=$fontScale): horizontal clipping $b (maxX=$maxX): ${n.config.getOrNull(SemanticsProperties.Text)}",
                )
            }
        } finally {
            scene.close()
        }
    }

    // issue: BM-005
    @Test fun configUsesCanonicalManifestKey() {
        assertEquals("kslabs-apps/kiran-beam", BeamUpdateConfig.REPO)
        assertEquals("kiran-beam", BeamUpdateConfig.APP_KEY)
        assertEquals("app", BeamUpdateConfig.PART)
    }

    @Test fun themeAndSettingsStatePersist() {
        val platform = TestPlatform()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        try {
            val state = BeamState(platform, scope, finder = RendererFinder(SsdpDiscovery(interfaceAddresses = { emptyList() })))
            assertEquals(ThemeChoice.System, state.themeChoice)
            assertFalse(state.settingsOpen)
            state.chooseTheme(ThemeChoice.Light)
            assertEquals(ThemeChoice.Light, platform.settings.themeChoice())
            state.settingsOpen = true
            assertTrue(state.settingsOpen)
            val again = BeamState(platform, scope, finder = RendererFinder(SsdpDiscovery(interfaceAddresses = { emptyList() })))
            assertEquals(ThemeChoice.Light, again.themeChoice)
        } finally {
            scope.cancel()
        }
    }

    @Test fun senderAndSettingsFitAllSizesLanguagesThemesAndFontScales() {
        if (!draws) return
        val langs = listOf(false to "en", true to "hi")
        val themes = listOf(ThemeChoice.Dark to "dark", ThemeChoice.Light to "light")
        val scales = listOf(1.0f to "fs10", 1.3f to "fs13")
        for (vp in viewports) {
            for ((hi, lang) in langs) {
                for ((theme, themeTag) in themes) {
                    for ((fs, fsTag) in scales) {
                        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
                        val platform = TestPlatform()
                        val state = BeamState(platform, scope, finder = RendererFinder(SsdpDiscovery(interfaceAddresses = { emptyList() })))
                        state.chooseLanguage(if (hi) LanguageChoice.Hindi else LanguageChoice.English)
                        state.chooseTheme(theme)
                        try {
                            val saveKey = vp.name in setOf("phone-393x852", "desktop-560x680", "tv-960x540", "tab-865x1385")
                            val homeShot = if (saveKey && fsTag == "fs10") "sender-home-${vp.name}-$lang-$themeTag" else null
                            checkScene("home-$lang-$themeTag", vp, fs, homeShot) {
                                BeamApp(platform, state)
                            }
                            state.settingsOpen = true
                            val settingsShot = if (saveKey) "settings-${vp.name}-$lang-$themeTag-$fsTag" else null
                            checkScene("settings-$lang-$themeTag", vp, fs, settingsShot) {
                                BeamApp(platform, state)
                            }
                        } finally {
                            scope.cancel()
                        }
                    }
                }
            }
        }
    }

    @Test fun tvSettingsLayoutFits43InchAndLarger() {
        if (!draws) return
        val tv = Viewport("tv-960x540", 960, 540)
        for ((hi, lang) in listOf(false to "en", true to "hi")) {
            for ((fs, fsTag) in listOf(1.0f to "fs10", 1.3f to "fs13")) {
                val updates = FakeUpdates()
                val platform = TestPlatform(updates)
                val choice = if (hi) LanguageChoice.Hindi else LanguageChoice.English
                val shot = "tv-settings-$lang-$fsTag"
                checkScene("tv-settings-$lang", tv, fs, shot) {
                    MaterialTheme(
                        colorScheme = darkColorScheme(
                            primary = Color(0xFF7C5CFF),
                            onPrimary = Color.White,
                            background = Color(0xFF0F0F14),
                            surface = Color(0xFF0F0F14),
                            surfaceVariant = Color(0xFF1C1B24),
                            onSurfaceVariant = Color(0xFFB4B0C6),
                            outlineVariant = Color(0xFF322F45),
                        ),
                    ) {
                        platform.ProvideLanguage(lang) {
                            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                                Box(Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 32.dp), contentAlignment = androidx.compose.ui.Alignment.TopCenter) {
                                    SettingsScreen(
                                        appVersion = "1.9.1",
                                        languageChoice = choice,
                                        onLanguage = {},
                                        updates = updates,
                                        onBack = {},
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
