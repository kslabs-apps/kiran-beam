package com.ks.beam.ui

import androidx.compose.foundation.background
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
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO
import kotlin.math.pow
import com.ks.beam.core.MediaSource
import com.ks.beam.core.RendererFinder
import com.ks.beam.core.SsdpDiscovery
import com.ks.beam.update.BeamUpdateConfig
import com.ks.beam.update.createBeamUpdates
import com.ks.utility.appupdate.GitHubRepo
import com.ks.utility.appupdate.HttpAnswer
import com.ks.utility.appupdate.UpdateEngine
import com.ks.utility.appupdate.UpdateHttp
import com.ks.utility.appupdate.UpdateManifest
import com.ks.utility.appupdate.UpdatePlatform
import com.ks.utility.appupdate.VerifiedUpdate
import com.ks.utility.appupdate.ui.AppUpdates
import com.ks.utility.appupdate.ui.HandedTo
import com.ks.utility.appupdate.ui.SharedAppUpdates
import com.ks.utility.appupdate.ui.UpdateInstall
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
            step = UpdateStep.Idle,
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
        val appearanceCalls: MutableList<Boolean> = mutableListOf(),
    ) : BeamPlatform {
        val data = mutableMapOf<String, String>()
        override val settings = object : SettingsStore {
            override fun getString(key: String) = data[key]
            override fun putString(key: String, value: String) { data[key] = value }
            override fun remove(key: String) { data.remove(key) }
        }
        override val systemLanguages = listOf("en")
        override suspend fun pickMedia(): MediaSource? = null
        override fun onAppearanceChanged(dark: Boolean) { appearanceCalls += dark }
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

    @Test fun settingsEscapeKeyClosesSettingsAndLeavesBeamAppActive() {
        val platform = TestPlatform()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        try {
            val state = BeamState(platform, scope, finder = RendererFinder(SsdpDiscovery(interfaceAddresses = { emptyList() })))
            state.settingsOpen = true
            val handled = state.handleKey(
                androidx.compose.ui.input.key.KeyEvent(
                    androidx.compose.ui.input.key.Key.Escape,
                    androidx.compose.ui.input.key.KeyEventType.KeyDown,
                ),
            )
            assertTrue(handled, "Escape inside Settings must be consumed")
            assertFalse(state.settingsOpen, "Settings must close without exiting the app")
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

    @Test fun themeSwitchUpdatesSystemBarAppearanceFromBeamApp() {
        if (!draws) return
        val platform = TestPlatform()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        try {
            val state = BeamState(platform, scope, finder = RendererFinder(SsdpDiscovery(interfaceAddresses = { emptyList() })))
            val scene = ImageComposeScene(393 * 2, 852 * 2, Density(2f, 1f)) {
                BeamApp(platform, state)
            }
            try {
                state.chooseTheme(ThemeChoice.Dark)
                var t = 0L
                repeat(4) { t += 50_000_000; scene.render(t) }
                assertEquals(true, platform.appearanceCalls.lastOrNull(), "Dark theme must request light status-bar icons")

                state.chooseTheme(ThemeChoice.Light)
                repeat(4) { t += 50_000_000; scene.render(t) }
                assertEquals(false, platform.appearanceCalls.lastOrNull(), "Light theme must request dark status-bar icons even on dark system")
            } finally {
                scene.close()
            }
        } finally {
            scope.cancel()
        }
    }

    @Test fun legacyUpdateAutoMigratesOnceIntoAutomatic() {
        val fakeInstall = object : UpdateInstall {
            override fun downloadDir(): File = File(System.getProperty("java.io.tmpdir"), "ks-beam-legacy-test")
            override fun install(update: VerifiedUpdate) = HandedTo.AndroidInstaller
            override fun openLink(url: String) {}
        }
        for ((legacy, expected) in listOf("false" to false, "true" to true)) {
            val platform = TestPlatform(updater = null)
            platform.data["update.auto"] = legacy
            val updates = createBeamUpdates(UpdatePlatform.ANDROID, "1.9.1", platform.settings, fakeInstall)
            assertEquals(expected, updates.state.value.automatic, "legacy update.auto=$legacy")
            assertEquals(legacy, platform.data["update.automatic"])
            assertFalse("update.auto" in platform.data, "legacy key must be removed after migration")
        }
        // Existing update.automatic wins over legacy update.auto.
        val existing = TestPlatform(updater = null)
        existing.data["update.auto"] = "false"
        existing.data["update.automatic"] = "true"
        val updates = createBeamUpdates(UpdatePlatform.ANDROID, "1.9.1", existing.settings, fakeInstall)
        assertTrue(updates.state.value.automatic)
        assertEquals("true", existing.data["update.automatic"])
        assertFalse("update.auto" in existing.data)
    }

    @Test fun busySessionDefersUpdatePopupUntilPlaybackEnds() {
        val manifest = """
            {"schema":1,"updated":"2026-12-28T00:00:00Z","apps":{"kiran-beam":{"app":{"android":{
              "version":"1.9.2","tag":"android-v1.9.2","asset":"ks-beam-v1.9.2.apk",
              "sha256":"${"a".repeat(64)}","summary":["Fix"]
            }}}}}
        """.trimIndent()
        val http = object : UpdateHttp {
            override fun get(url: String, headers: Map<String, String>, maxBytes: Int) =
                if (url == UpdateManifest.URL || url == UpdateManifest.FALLBACK_URL) HttpAnswer(200, manifest.toByteArray())
                else HttpAnswer(404, ByteArray(0))
            override fun download(url: String, to: File, progress: (Long, Long) -> Unit) = error("not used")
        }
        val platform = TestPlatform(updater = null)
        platform.data["update.automatic"] = "true"
        var busy = true
        val engine = UpdateEngine(
            repo = requireNotNull(GitHubRepo.parse(BeamUpdateConfig.REPO)),
            app = BeamUpdateConfig.APP_KEY,
            part = BeamUpdateConfig.PART,
            platform = UpdatePlatform.ANDROID,
            currentVersion = "1.9.1",
            store = object : com.ks.utility.appupdate.UpdateStore {
                override fun get(key: String) = platform.data[key]
                override fun put(key: String, value: String?) {
                    if (value == null) platform.data.remove(key) else platform.data[key] = value
                }
            },
            http = http,
        )
        val updates = SharedAppUpdates(
            engine = engine,
            system = object : UpdateInstall {
                override fun downloadDir(): File = File(System.getProperty("java.io.tmpdir"), "ks-beam-busy-test")
                override fun install(update: VerifiedUpdate) = HandedTo.AndroidInstaller
                override fun openLink(url: String) {}
            },
            isBusy = { busy },
            scope = CoroutineScope(Dispatchers.Unconfined),
        )
        updates.onAppOpened()
        assertFalse(updates.state.value.popup, "UpdatePopup must wait while casting or live sharing")
        assertTrue(engine.showAtStart, "deferred update must be queued for when session ends")

        busy = false
        updates.onAppOpened()
        assertTrue(updates.state.value.popup, "UpdatePopup must show once playback/casting ends")
    }

    @Test fun receiverUpdatePopupHidesDuringCastAndLiveAndReturnsWhenIdle() {
        if (!draws) return
        val updates = FakeUpdates(
            UpdatesState(
                version = "1.9.1",
                automatic = true,
                news = UpdateNews("1.9.2", listOf("Bug fixes")),
                popup = true,
                step = UpdateStep.Idle,
            ),
        )
        val platform = TestPlatform(updates)
        val showing = androidx.compose.runtime.mutableStateOf(false)
        val live = androidx.compose.runtime.mutableStateOf(false)
        val scene = ImageComposeScene(960 * 2, 540 * 2, Density(2f, 1f)) {
            MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFF7C5CFF), background = Color(0xFF0F0F14), surface = Color(0xFF1C1B24))) {
                platform.ProvideLanguage("en") {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        ReceiverUpdatePopup(showing = showing.value, live = live.value, updates = updates, appName = "Kiran Beam")
                    }
                }
            }
        }
        fun popupVisible(): Boolean {
            var t = 0L
            repeat(6) { t += 50_000_000; scene.render(t) }
            val nodes = mutableListOf<SemanticsNode>()
            fun collect(n: SemanticsNode) { nodes += n; n.children.forEach(::collect) }
            scene.semanticsOwners.forEach { collect(it.rootSemanticsNode) }
            return nodes.any { n ->
                n.config.getOrNull(SemanticsProperties.TestTag) == com.ks.utility.appupdate.ui.UpdateTags.INSTALL ||
                    n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { "1.9.2" in it.text }
            }
        }
        try {
            assertTrue(popupVisible(), "UpdatePopup should be shown while receiver is idle")
            assertTrue(updates.state.value.popup)

            showing.value = true
            assertFalse(popupVisible(), "UpdatePopup must hide while a cast is showing")
            assertTrue(updates.state.value.popup, "UpdatePopup state must stay pending until dismissed")

            showing.value = false
            assertTrue(popupVisible(), "UpdatePopup must reappear when cast ends")

            live.value = true
            assertFalse(popupVisible(), "UpdatePopup must hide while a live screen share is active")
            assertTrue(updates.state.value.popup)

            live.value = false
            assertTrue(popupVisible(), "UpdatePopup must reappear when live screen share ends")
        } finally {
            scene.close()
        }
    }

    private fun relativeLuminance(rgb: Int): Double {
        fun channel(v: Int): Double {
            val s = v / 255.0
            return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        }
        val r = (rgb ushr 16) and 0xFF
        val g = (rgb ushr 8) and 0xFF
        val b = rgb and 0xFF
        return 0.2126 * channel(r) + 0.7152 * channel(g) + 0.0722 * channel(b)
    }

    private fun contrastRatio(rgbA: Int, rgbB: Int): Double {
        val la = relativeLuminance(rgbA)
        val lb = relativeLuminance(rgbB)
        return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
    }

    private fun maxHeadingContrastAgainstBackground(
        pngBytes: ByteArray,
        scene: ImageComposeScene,
        headingText: String,
        bgRgb: Int = 0x0F0F14,
    ): Double {
        val nodes = mutableListOf<SemanticsNode>()
        fun collect(n: SemanticsNode) { nodes += n; n.children.forEach(::collect) }
        scene.semanticsOwners.forEach { collect(it.rootSemanticsNode) }
        val heading = nodes.firstOrNull { n ->
            n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == headingText }
        } ?: error("heading '$headingText' not found in semantics")
        val img = ImageIO.read(ByteArrayInputStream(pngBytes))
        val b = heading.boundsInRoot
        val x0 = b.left.toInt().coerceIn(0, img.width - 1)
        val y0 = b.top.toInt().coerceIn(0, img.height - 1)
        val x1 = b.right.toInt().coerceIn(x0 + 1, img.width)
        val y1 = b.bottom.toInt().coerceIn(y0 + 1, img.height)
        var best = 1.0
        for (y in y0 until y1) {
            for (x in x0 until x1) {
                val c = contrastRatio(img.getRGB(x, y) and 0xFFFFFF, bgRgb)
                if (c > best) best = c
            }
        }
        return best
    }

    private fun tvDarkScheme() = darkColorScheme(
        primary = Color(0xFF7C5CFF),
        onPrimary = Color.White,
        secondaryContainer = Color(0xFF2A2440),
        onSecondaryContainer = Color(0xFFE6E0FF),
        background = Color(0xFF0F0F14),
        surface = Color(0xFF0F0F14),
        surfaceVariant = Color(0xFF1C1B24),
        onSurfaceVariant = Color(0xFFB4B0C6),
        outlineVariant = Color(0xFF322F45),
    )

    @Test fun tvSettingsContainerRendersReadableContrastAndCatchesBareBoxBug() {
        if (!draws) return
        val updates = FakeUpdates()
        val platform = TestPlatform(updates)
        fun renderHeadingContrast(useSurface: Boolean): Double {
            val scene = ImageComposeScene(960 * 2, 540 * 2, Density(2f, 1f)) {
                MaterialTheme(colorScheme = tvDarkScheme()) {
                    platform.ProvideLanguage("en") {
                        if (useSurface) {
                            Surface(Modifier.fillMaxSize(), color = Color(0xFF0F0F14), contentColor = Color.White) {
                                Box(Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 32.dp), contentAlignment = androidx.compose.ui.Alignment.TopCenter) {
                                    SettingsScreen("1.9.1", LanguageChoice.English, {}, updates, {})
                                }
                            }
                        } else {
                            Box(Modifier.fillMaxSize().background(Color(0xFF0F0F14))) {
                                Box(Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 32.dp), contentAlignment = androidx.compose.ui.Alignment.TopCenter) {
                                    SettingsScreen("1.9.1", LanguageChoice.English, {}, updates, {})
                                }
                            }
                        }
                    }
                }
            }
            try {
                var t = 0L
                repeat(6) { t += 50_000_000; scene.render(t) }
                val png = scene.render(t).encodeToData(EncodedImageFormat.PNG)!!.bytes
                return maxHeadingContrastAgainstBackground(png, scene, "Settings", 0x0F0F14)
            } finally {
                scene.close()
            }
        }

        val brokenContrast = renderHeadingContrast(useSurface = false)
        assertTrue(brokenContrast < 4.5, "bare Box without Surface must fail readability check (got $brokenContrast)")

        val fixedContrast = renderHeadingContrast(useSurface = true)
        assertTrue(fixedContrast >= 4.5, "ReceiverScreen Surface(0xFF0F0F14, White) must have >= 4.5:1 text contrast (got $fixedContrast)")
    }

    @Test fun tvSettingsLayoutFits43InchAndLarger() {
        if (!draws) return
        val tv = Viewport("tv-960x540", 960, 540)
        for ((hi, lang) in listOf(false to "en", true to "hi")) {
            val expectedTitle = if (hi) "सेटिंग्स" else "Settings"
            for ((fs, fsTag) in listOf(1.0f to "fs10", 1.3f to "fs13")) {
                val updates = FakeUpdates()
                val platform = TestPlatform(updates)
                val choice = if (hi) LanguageChoice.Hindi else LanguageChoice.English
                val shot = "tv-settings-$lang-$fsTag"
                checkScene("tv-settings-$lang", tv, fs, shot) {
                    MaterialTheme(colorScheme = tvDarkScheme()) {
                        platform.ProvideLanguage(lang) {
                            Surface(Modifier.fillMaxSize(), color = Color(0xFF0F0F14), contentColor = Color.White) {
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
                val contrastScene = ImageComposeScene(tv.widthDp * 2, tv.heightDp * 2, Density(2f, fs)) {
                    MaterialTheme(colorScheme = tvDarkScheme()) {
                        platform.ProvideLanguage(lang) {
                            Surface(Modifier.fillMaxSize(), color = Color(0xFF0F0F14), contentColor = Color.White) {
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
                try {
                    var t = 0L
                    repeat(6) { t += 50_000_000; contrastScene.render(t) }
                    val png = contrastScene.render(t).encodeToData(EncodedImageFormat.PNG)!!.bytes
                    val ratio = maxHeadingContrastAgainstBackground(png, contrastScene, expectedTitle, 0x0F0F14)
                    assertTrue(ratio >= 4.5, "tv-settings-$lang-$fsTag '$expectedTitle' contrast too low: $ratio")
                } finally {
                    contrastScene.close()
                }
            }
        }
    }
}
