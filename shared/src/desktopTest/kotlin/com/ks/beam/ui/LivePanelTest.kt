package com.ks.beam.ui

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import com.ks.beam.core.DeviceDescription
import com.ks.beam.core.FakeRenderer
import com.ks.beam.core.MediaSource
import com.ks.beam.core.Renderer
import com.ks.beam.core.RendererFinder
import com.ks.beam.core.SsdpDiscovery
import com.ks.beam.core.live.DevOnlyCodePairing
import com.ks.beam.core.live.LiveEnd
import com.ks.beam.core.live.LiveFormat
import com.ks.beam.core.live.LiveResult
import com.ks.beam.core.live.LiveShow
import com.ks.beam.core.live.LiveWindow
import com.ks.beam.core.live.QuickReceiver
import com.ks.beam.core.live.ShowEnd
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.jetbrains.skia.EncodedImageFormat
import java.awt.EventQueue
import java.io.File
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The entry as it looks and as a screen reader and the keyboard find it, drawn without a window.
 * `KS_BEAM_SHOTS=<folder>` also writes each state as a picture, in both themes and languages.
 */
@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class LivePanelTest {
    // Skia's library needs a graphics library that CI's Linux machine may not have; Mac and Windows run it.
    private val draws = !System.getProperty("os.name").startsWith("Linux")
    private val shots = System.getenv("KS_BEAM_SHOTS")?.takeIf { it.isNotBlank() }?.let(::File)

    private class Look(private val light: Boolean, override val live: LiveScreens) : BeamPlatform {
        override val settings = object : SettingsStore {
            override fun getString(key: String): String? = null
            override fun putString(key: String, value: String) {}
        }
        override val systemLanguages = listOf("en")
        override suspend fun pickMedia(): MediaSource? = null
        @Composable override fun colorScheme(): ColorScheme? =
            if (light) lightColorScheme(primary = Color(0xFF5B3FD6), secondaryContainer = Color(0xFFE6E0FF)) else null
        @Composable override fun ProvideLanguage(language: String, content: @Composable () -> Unit) {
            remember(language) { Locale.setDefault(Locale.forLanguageTag(language)) }
            key(language) { content() }
        }
    }

    private fun draw(platform: Look, state: BeamState, width: Int, height: Int) =
        ImageComposeScene(width * 2, height * 2, Density(2f)) { BeamApp(platform, state) }

    private inner class Page(light: Boolean, hindi: Boolean, private val screens: FakeScreens, width: Int = 560, height: Int = 680) : AutoCloseable {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        private val state: BeamState
        private val scene: ImageComposeScene
        val live: LiveState
        private val label = (if (light) "light" else "dark") + "-" + (if (hindi) "hi" else "en")
        private var at = 0L

        init {
            val platform = Look(light, screens)
            val alone = RendererFinder(SsdpDiscovery(interfaceAddresses = { emptyList() }))
            state = on { BeamState(platform, scope, finder = alone, pairing = { DevOnlyCodePairing(it) }) }
            on { state.chooseLanguage(if (hindi) LanguageChoice.Hindi else LanguageChoice.English) }
            scene = on { draw(platform, state, width, height) }
            live = state.live!!
            settle()
        }

        fun <T> on(block: () -> T): T {
            if (EventQueue.isDispatchThread()) return block()
            var r: Result<T>? = null
            EventQueue.invokeAndWait { r = runCatching(block) }
            return r!!.getOrThrow()
        }

        fun settle() = repeat(12) { on { at += 50_000_000; scene.render(at) }; Thread.sleep(15) }
        fun waitFor(what: String, check: () -> Boolean) {
            val end = System.currentTimeMillis() + 8_000
            while (System.currentTimeMillis() < end) { if (on(check)) return settle(); Thread.sleep(10) }
            throw AssertionError("not in 8 s: $what")
        }

        fun shot(name: String) {
            settle()
            val folder = shots ?: return
            folder.mkdirs()
            on { File(folder, "$name-$label.png").writeBytes(scene.render(at).encodeToData(EncodedImageFormat.PNG)!!.bytes) }
        }

        fun nodes(): List<SemanticsNode> = on {
            fun all(n: SemanticsNode): List<SemanticsNode> = listOf(n) + n.children.flatMap(::all)
            scene.semanticsOwners.flatMap { all(it.rootSemanticsNode) }
        }
        fun words(n: SemanticsNode) = (n.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() +
            n.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }).joinToString(" ")
        fun node(text: String) = nodes().firstOrNull { text in words(it) && SemanticsActions.OnClick in it.config } ?: error("nothing to press named \"$text\" in ${nodes().map(::words).filter { it.isNotEmpty() }}")
        fun press(text: String) { on { node(text) }.let { n -> on { n.config[SemanticsActions.OnClick].action!!() } }; settle() }
        fun key(key: Key, shift: Boolean = false) {
            on {
                scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown, isShiftPressed = shift))
                scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp, isShiftPressed = shift))
            }
            settle()
        }
        fun has(text: String) = nodes().any { text in words(it) }

        fun open(tv: Renderer) {
            on { state.selected = tv; live.open(tv) }
            waitFor("the TV") { live.way != null && live.permitted != null }
        }

        override fun close() { on { live.giveWay(); scene.close() }; scope.cancel() }
    }

    private object NoShow : LiveShow {
        override fun started(name: String) {}
        override fun format(f: LiveFormat) {}
        override fun frame(annexB: ByteArray, ptsUs: Long, key: Boolean, receivedNs: Long) {}
        override fun lost() {}
        override fun back() {}
        override fun ended(reason: ShowEnd) {}
    }

    private fun withTv(test: (quick: Renderer, slow: Renderer) -> Unit) = FakeRenderer().use { dlna ->
        QuickReceiver({ DevOnlyCodePairing("123456") }, NoShow).use { tv ->
            val slow = assertNotNull(DeviceDescription.fetch(dlna.location))
            test(slow.copy(name = "Living Room TV", livePort = tv.port), slow.copy(name = "Projector"))
        }
    }

    private val some = listOf(LiveWindow(7, "Claude", "Kiran Beam"), LiveWindow(8, "Notes", "Shopping list"), LiveWindow(9, "Safari", ""))

    @Test fun everyStateInBothThemesAndLanguages() {
        if (!draws) return
        withTv { quick, slow ->
            for (light in listOf(false, true)) for (hindi in listOf(false, true)) {
                if (shots == null && light != hindi) continue // both themes and both languages, once each
                Page(light, hindi, FakeScreens(open = some)).use { p ->
                    p.on { p.live.leave() }
                    p.open(quick)
                    p.shot("01-one-app")
                    p.on { p.live.window = some[0]; p.live.typeCode("123456") }
                    p.shot("02-one-app-chosen")
                    p.on { p.live.choose(LiveChoice.Part) }
                    p.shot("03-part")
                    p.on { p.live.choose(LiveChoice.Whole) }
                    p.shot("04-whole")
                    p.on { p.live.choose(LiveChoice.SecondScreen) }
                    p.shot("05-second")
                    for ((n, c) in LiveChoice.entries.withIndex()) {
                        p.on { p.live.choose(c); p.live.typeCode("123456"); if (p.live.window == null) p.live.window = p.live.windows?.first(); p.live.start() }
                        p.waitFor("$c is shown") { p.live.phase == LivePhase.Showing }
                        p.shot("1$n-showing-${c.name.lowercase()}")
                        p.on { p.live.stop() }
                        p.live.awaitStopped()
                        Thread.sleep(150) // the TV frees the old session
                    }
                    p.shot("20-stopped")
                    p.on { p.live.typeCode("999999"); p.live.choose(LiveChoice.Whole); p.live.start() }
                    p.waitFor("the wrong code") { p.live.result == LiveResult.WrongCode }
                    p.shot("21-wrong-code")
                    p.on { p.live.leave() }
                    p.open(slow)
                    p.shot("30-projector")
                    p.on { p.live.choose(LiveChoice.Whole); p.live.start() }
                    p.waitFor("the projector") { p.live.phase == LivePhase.Showing }
                    p.shot("31-projector-showing")
                }
                Page(light, hindi, FakeScreens(allowed = false)).use { p ->
                    p.open(quick)
                    p.shot("40-no-permission-yet")
                    p.on { p.live.typeCode("123456"); p.live.start() }
                    p.waitFor("the reason") { p.live.phase == LivePhase.Permission }
                    p.shot("41-permission-why")
                    p.on { p.live.askPermission() }
                    p.shot("42-permission-asked")
                }
                Page(light, hindi, FakeScreens(open = some, screens = listOf(1, 2)), width = 360, height = 480).use { p ->
                    p.open(quick)
                    p.on { p.live.choose(LiveChoice.Part) }
                    p.shot("50-small-window")
                }
            }
        }
    }

    @Test fun slowWayKeepsItsExactNoticeInEnglishAndHindi() {
        if (!draws) return
        withTv { _, slow ->
            Page(light = false, hindi = false, FakeScreens(open = some)).use { p ->
                p.open(slow)
                assertTrue(p.has("For watching only: the picture is about 3 seconds late."))
                assertTrue(!p.has("Code on the TV"))
                p.on { p.live.choose(LiveChoice.Whole); p.live.start() }
                p.waitFor("showing on projector") { p.live.phase == LivePhase.Showing }
                assertTrue(p.has("For watching only: the picture is about 3 seconds late."))
            }
            Page(light = false, hindi = true, FakeScreens(open = some)).use { p ->
                p.open(slow)
                assertTrue(p.has("सिर्फ़ देखने के लिए: तस्वीर करीब 3 सेकंड देर से आती है।"))
                assertTrue(!p.has("टीवी पर दिख रहा कोड"))
                p.on { p.live.choose(LiveChoice.Whole); p.live.start() }
                p.waitFor("showing on projector") { p.live.phase == LivePhase.Showing }
                assertTrue(p.has("सिर्फ़ देखने के लिए: तस्वीर करीब 3 सेकंड देर से आती है।"))
            }
        }
    }

    @Test fun aScreenReaderAndTheKeyboardFindEverything() {
        if (!draws) return
        withTv { quick, slow ->
            val screens = FakeScreens(open = some)
            Page(light = false, hindi = false, screens).use { p ->
                p.open(quick)
                val cards = p.nodes().filter { it.config.getOrNull(SemanticsProperties.Role) == Role.RadioButton }
                assertEquals(listOf("One app", "Part of the screen", "Whole screen", "Second screen"), cards.map { p.words(it).substringBefore(" Only").substringBefore(" What").substringBefore(" Everything").substringBefore(" Extra") })
                assertEquals(listOf(true, false, false, false), cards.map { it.config[SemanticsProperties.Selected] })
                assertTrue(SemanticsProperties.Disabled in p.node("Start").config, "start before an app was chosen")
                p.press("App to show")
                assertTrue(p.has("Notes: Shopping list") && p.has("Safari"))
                p.press("Notes: Shopping list")
                assertEquals(some[1], p.on { p.live.window })
                p.press("Part of the screen")
                assertTrue(p.has("Only what lies inside the orange frame is on the TV."))
                // Tab reaches the frame's box; the arrows move the frame, with Shift they resize it.
                val before = p.on { p.live.area!! }
                var tabs = 0
                while (p.nodes().none { it.config.getOrNull(SemanticsProperties.Focused) == true && "Frame" in p.words(it) }) {
                    p.key(Key.Tab)
                    check(++tabs < 30) { "Tab never reaches the frame" }
                }
                p.key(Key.DirectionRight)
                p.key(Key.DirectionDown, shift = true)
                val after = p.on { p.live.area!! }
                assertEquals(before.copy(x = before.x + 20, height = before.height + 20), after)
                p.on { p.live.typeCode("123456") }
                p.settle()
                p.press("Start")
                p.waitFor("shown") { p.live.phase == LivePhase.Showing }
                assertTrue(p.has("On Living Room TV now"))
                p.press("Stop showing")
                assertTrue(p.has("Stopped. Nothing from this device is on the TV now."))
                p.live.awaitStopped()
                p.press("Back")
                p.open(slow)
                assertTrue(p.has("For watching only: the picture is about 3 seconds late."))
                assertTrue(p.has("too late to work on"))
                assertTrue(!p.has("Code on the TV"), "no code field on the slow way")
            }
            screens.captures.forEach { assertTrue(it.closed); it.end(LiveEnd.Stopped) }
        }
    }
}
