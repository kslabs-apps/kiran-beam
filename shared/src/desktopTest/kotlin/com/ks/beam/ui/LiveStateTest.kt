package com.ks.beam.ui

import androidx.compose.runtime.Composable
import com.ks.beam.core.BytesMedia
import com.ks.beam.core.DeviceDescription
import com.ks.beam.core.FakeRenderer
import com.ks.beam.core.MediaSource
import com.ks.beam.core.Renderer
import com.ks.beam.core.live.DevOnlyCodePairing
import com.ks.beam.core.live.LiveArea
import com.ks.beam.core.live.LiveEnd
import com.ks.beam.core.live.LiveFormat
import com.ks.beam.core.live.LiveResult
import com.ks.beam.core.live.LiveShow
import com.ks.beam.core.live.LiveWay
import com.ks.beam.core.live.LiveWhat
import com.ks.beam.core.live.LiveWindow
import com.ks.beam.core.live.QuickReceiver
import com.ks.beam.core.live.ShowEnd
import com.ks.beam.ui.LiveState.Companion.inside
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** "Show on the TV" from the first tap to the end, with a made-up screen and TVs on this computer (specs/live.md, section 5). */
class LiveStateTest {
    private val main = Executors.newSingleThreadExecutor { r -> Thread(r, "test-main").apply { isDaemon = true } }.asCoroutineDispatcher()

    /** On the interface's one thread, as the app does it. */
    private fun <T> on(block: () -> T): T = runBlocking { withContext(main) { block() } }

    private fun waitFor(what: String, ms: Long = 8_000, check: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (on(check)) return; Thread.sleep(10) }
        throw AssertionError("not in $ms ms: $what")
    }

    /** Kiran Beam on a TV: our own receiver, and a description that names its port. */
    private class Tv : AutoCloseable {
        val events = CopyOnWriteArrayList<String>()
        @Volatile var frames = 0
        private val dlna = FakeRenderer()
        val receiver = QuickReceiver({ DevOnlyCodePairing("123456") }, object : LiveShow {
            override fun started(name: String) { events += "started $name" }
            override fun format(f: LiveFormat) {}
            override fun frame(annexB: ByteArray, ptsUs: Long, key: Boolean, receivedNs: Long) { frames++ }
            override fun lost() { events += "lost" }
            override fun back() { events += "back" }
            override fun ended(reason: ShowEnd) { events += "ended $reason" }
        })
        fun renderer(port: Int = receiver.port): Renderer = assertNotNull(DeviceDescription.fetch(dlna.location)).copy(livePort = port)
        override fun close() { receiver.close(); dlna.close() }
    }

    private fun withLive(screens: FakeScreens, test: (LiveState) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + main)
        val state = LiveState(screens, scope, quickAllowed = true, pairing = { DevOnlyCodePairing(it) })
        try { test(state) } finally { on { state.giveWay() }; state.awaitStopped(); scope.cancel() }
    }

    private fun LiveState.openFor(tv: Renderer) {
        on { open(tv) }
        waitFor("the TV answered and the screens are known") { way != null && permitted != null }
    }

    private fun LiveState.showQuick(tv: Tv, choice: LiveChoice = LiveChoice.Window) {
        openFor(tv.renderer())
        on { typeCode("123456"); choose(choice); if (choice == LiveChoice.Window) window = windows!!.first() }
        assertTrue(on { canStart }, "start is offered")
        on { start() }
        waitFor("it is shown; ended $result") { phase == LivePhase.Showing }
    }

    /** Nothing is left on the computer. */
    private fun FakeScreens.assertFree() {
        assertTrue(captures.all { it.closed }, "a capture runs on")
        assertTrue(outlines.all { it.closed }, "an outline stays")
        assertEquals(0, awake, "the computer is kept awake")
        assertEquals(0, shared, "the system still shares the screen")
    }

    @Test fun nothingOfTheCaptureIsTouchedBeforeTheEntryIsOpened() {
        val screens = FakeScreens()
        withBeam(screens) { state ->
            FakeRenderer().use { tv ->
                on { state.selected = DeviceDescription.fetch(tv.location) }
                Thread.sleep(200)
                assertEquals(emptyList(), screens.calls.toList())
            }
        }
    }

    @Test fun everyChoiceShowsWhatItSaysAndStopFreesAll() {
        for (choice in LiveChoice.entries) Tv().use { tv ->
            val screens = FakeScreens()
            withLive(screens) { state ->
                on { state.stopLabel = "Stop it" }
                state.showQuick(tv, choice)
                val what = screens.captures.single().what
                when (choice) {
                    LiveChoice.Window -> assertEquals(LiveWhat.Window(7), what)
                    LiveChoice.Part -> assertEquals(LiveWhat.Part(1, state.area!!), what)
                    LiveChoice.Whole -> assertEquals(LiveWhat.Whole(1), what)
                    LiveChoice.SecondScreen -> assertEquals(LiveWhat.SecondScreen(1920, 1080), what)
                }
                assertEquals(what, screens.outlines.single().what, "the outline is around what is shown")
                assertEquals("Stop it", screens.outlines.single().label)
                assertEquals(1, screens.awake)
                waitFor("pictures reach the TV") { tv.frames > 3 }
                assertEquals("started Test Mac", tv.events.first())
                on { state.stop() }
                assertEquals(LiveResult.Stopped, on { state.result })
                state.awaitStopped()
                screens.assertFree()
                waitFor("the TV is told") { tv.events.last() == "ended Stopped" }
                assertEquals(LivePhase.Choosing, on { state.phase })
            }
        }
    }

    @Test fun theOutlinesOwnButtonStops() = Tv().use { tv ->
        val screens = FakeScreens()
        withLive(screens) { state ->
            state.showQuick(tv, LiveChoice.SecondScreen)
            screens.outlines.single().onStop() // from AppKit's thread
            waitFor("stopped") { state.result == LiveResult.Stopped }
            state.awaitStopped()
            screens.assertFree()
        }
    }

    @Test fun theFrameIsThereBeforeTheStartAndMovesWhatIsShown() = Tv().use { tv ->
        val screens = FakeScreens()
        withLive(screens) { state ->
            state.openFor(tv.renderer())
            on { state.choose(LiveChoice.Part) }
            val frame = screens.outlines.single()
            assertTrue(on { state.frameShown } && !frame.closed)
            assertNull(frame.label, "no stop button while nothing is shown")
            assertTrue(screens.captures.isEmpty())
            frame.onMoved(LiveArea(10.0, 20.0, 640.0, 360.0))
            waitFor("the new place") { state.area == LiveArea(10.0, 20.0, 640.0, 360.0) }
            on { state.typeCode("123456"); state.start() }
            waitFor("shown") { state.phase == LivePhase.Showing }
            assertEquals(1, screens.outlines.size, "the same frame stays")
            assertEquals(LiveWhat.Part(1, LiveArea(10.0, 20.0, 640.0, 360.0)), screens.captures.single().what)
            frame.onMoved(LiveArea(30.0, 20.0, 640.0, 360.0))
            waitFor("moved while shown") { screens.captures.single().moves.lastOrNull() == LiveArea(30.0, 20.0, 640.0, 360.0) }
            on { state.nudge(dx = -100.0, dw = 40.0) } // the keyboard's way, held at the edge
            assertEquals(LiveArea(0.0, 20.0, 680.0, 360.0), frame.area)
            assertEquals(LiveArea(0.0, 20.0, 680.0, 360.0), screens.captures.single().moves.last())
            on { state.choose(LiveChoice.Whole) }
            assertEquals(LiveChoice.Part, on { state.choice }, "the choice is fixed while something is shown")
        }
        screens.assertFree()
    }

    @Test fun leavingTakesTheFrameAway() = Tv().use { tv ->
        val screens = FakeScreens()
        withLive(screens) { state ->
            state.openFor(tv.renderer())
            on { state.choose(LiveChoice.Part); state.choose(LiveChoice.Whole) }
            assertTrue(screens.outlines.single().closed)
            on { state.choose(LiveChoice.Part); state.leave() }
            assertTrue(screens.outlines.all { it.closed })
            assertNull(on { state.tv })
        }
    }

    @Test fun thePermissionIsAskedOnlyAfterStartAndASentence() = Tv().use { tv ->
        val screens = FakeScreens(allowed = false)
        withLive(screens) { state ->
            state.openFor(tv.renderer())
            assertNull(on { state.windows })
            on { state.typeCode("123456") }
            assertTrue(on { state.canStart }, "start leads to the explanation")
            on { state.start() }
            waitFor("the reason") { state.phase == LivePhase.Permission }
            assertFalse("ask" in screens.calls, "asked before the user read why")
            on { state.askPermission() }
            waitFor("asked") { "ask" in screens.calls }
            assertEquals(LivePhase.PermissionAsked, on { state.phase })
            on { state.openPermissionSettings() }
            assertTrue("settings" in screens.calls)
            // "Don't Allow": back to the choices, nothing hangs, and Start explains again.
            on { state.leavePermission() }
            assertEquals(LivePhase.Choosing, on { state.phase })
            on { state.start() }
            waitFor("the reason again") { state.phase == LivePhase.Permission }
            assertTrue(screens.captures.isEmpty())
            assertEquals(1, screens.calls.count { it == "ask" })
            // Allowed after all: the list comes, and it works.
            screens.allowed = true
            on { state.leavePermission() }
            waitFor("the windows") { state.windows?.size == 2 }
            on { state.window = state.windows!!.first(); state.start() }
            waitFor("shown") { state.phase == LivePhase.Showing }
        }
        screens.assertFree()
    }

    @Test fun aPermissionTakenBackEndsWithItsOwnReason() = Tv().use { tv ->
        val screens = FakeScreens()
        withLive(screens) { state ->
            state.showQuick(tv, LiveChoice.Whole)
            screens.allowed = false
            screens.captures.single().end(LiveEnd.NoPermission)
            waitFor("ended") { state.result == LiveResult.NoPermission }
            waitFor("known") { state.permitted == false }
            on { state.start() }
            waitFor("the way to allow it") { state.phase == LivePhase.Permission }
        }
    }

    @Test fun aClosedWindowEndsIt() = Tv().use { tv ->
        val screens = FakeScreens()
        withLive(screens) { state ->
            state.showQuick(tv)
            screens.open = listOf(LiveWindow(8, "Safari", ""))
            screens.captures.single().end(LiveEnd.WindowClosed)
            waitFor("ended") { state.result == LiveResult.WindowClosed }
            state.awaitStopped()
            screens.assertFree()
            waitFor("the closed window is no longer chosen") { state.window == null && state.windows?.size == 1 }
            assertFalse(on { state.canStart })
        }
    }

    @Test fun aStopOnTheTvEndsIt() = Tv().use { tv ->
        val screens = FakeScreens()
        withLive(screens) { state ->
            state.showQuick(tv)
            tv.receiver.stop()
            waitFor("ended") { state.result == LiveResult.StoppedOnTv }
            state.awaitStopped()
            screens.assertFree()
        }
    }

    @Test fun aWrongCodeIsSaidAndTypedAgain() = Tv().use { tv ->
        val screens = FakeScreens()
        withLive(screens) { state ->
            state.openFor(tv.renderer())
            on { state.choose(LiveChoice.Whole); state.typeCode("65 43-21999") }
            assertEquals("654321", on { state.code })
            on { state.start() }
            waitFor("refused") { state.result == LiveResult.WrongCode }
            assertEquals("", on { state.code })
            assertFalse(on { state.canStart })
            assertTrue(screens.captures.isEmpty(), "nothing is read before the TV has accepted")
            screens.assertFree()
        }
    }

    @Test fun aBusyTvIsSaid() {
        val dlna = FakeRenderer()
        val firstPairing = com.ks.beam.core.live.PairedLivePairing(ByteArray(32) { 1 })
        val secondPairing = com.ks.beam.core.live.PairedLivePairing(ByteArray(32) { 2 })
        val receiver = QuickReceiver.forPairings({ listOf(firstPairing, secondPairing) }, object : LiveShow {
            override fun started(name: String) {}
            override fun format(f: LiveFormat) {}
            override fun frame(annexB: ByteArray, ptsUs: Long, key: Boolean, receivedNs: Long) {}
            override fun lost() {}
            override fun back() {}
            override fun ended(reason: ShowEnd) {}
        })
        try {
            val renderer = assertNotNull(DeviceDescription.fetch(dlna.location)).copy(livePort = receiver.port)
            val firstScope = CoroutineScope(SupervisorJob() + main)
            val secondScope = CoroutineScope(SupervisorJob() + main)
            val first = LiveState(FakeScreens(), firstScope, quickAllowed = true, pairing = { firstPairing })
            val second = LiveState(FakeScreens(), secondScope, quickAllowed = true, pairing = { secondPairing })
            try {
                first.openFor(renderer)
                on { first.typeCode("123456"); first.choose(LiveChoice.Window); first.window = first.windows!!.first(); first.start() }
                waitFor("first shown") { first.phase == LivePhase.Showing }
                second.openFor(renderer)
                on { second.choose(LiveChoice.Whole); second.typeCode("654321"); second.start() }
                waitFor("busy") { second.result == LiveResult.Busy }
                assertEquals(LivePhase.Showing, on { first.phase })
            } finally {
                on { second.giveWay(); first.giveWay() }
                second.awaitStopped(); first.awaitStopped()
                secondScope.cancel(); firstScope.cancel()
            }
        } finally {
            receiver.close(); dlna.close()
        }
    }

    @Test fun aLostConnectionIsSaidComesBackAndEndsAtLast() = Tv().use { tv ->
        val screens = FakeScreens()
        Wire(tv.receiver.port).use { wire ->
            withLive(screens) { state ->
                state.openFor(tv.renderer(wire.port))
                on { state.choose(LiveChoice.Whole); state.typeCode("123456"); state.start() }
                waitFor("shown") { state.phase == LivePhase.Showing }
                wire.cut()
                waitFor("lost") { state.lost }
                waitFor("back") { !state.lost && state.phase == LivePhase.Showing }
                wire.close()
                waitFor("lost for good", 15_000) { state.result == LiveResult.NetworkLost }
                state.awaitStopped()
                screens.assertFree()
            }
        }
    }

    @Test fun aTvThatIsOffIsSaid() = Tv().use { tv ->
        val gone = ServerSocket(0).use { it.localPort }
        val screens = FakeScreens()
        withLive(screens) { state ->
            state.openFor(tv.renderer(gone))
            on { state.choose(LiveChoice.Whole); state.typeCode("123456"); state.start() }
            waitFor("no answer") { state.result == LiveResult.NoConnection }
            screens.assertFree()
        }
    }

    @Test fun stopWhileItStartsLeavesNothingBehind() = Tv().use { tv ->
        val screens = FakeScreens()
        withLive(screens) { state ->
            state.openFor(tv.renderer())
            on { state.choose(LiveChoice.Whole); state.typeCode("123456"); state.start() }
            waitFor("starting") { state.busy }
            on { state.stop() }
            Thread.sleep(600)
            assertEquals(LivePhase.Choosing, on { state.phase })
            screens.assertFree()
        }
    }

    @Test fun aSecondScreenNeedsBothThisComputerAndTheQuickWay() {
        Tv().use { tv ->
            withLive(FakeScreens(addsScreen = false)) { state ->
                state.openFor(tv.renderer())
                assertEquals(SecondScreen.NotOnThisComputer, on { state.second })
                on { state.choose(LiveChoice.SecondScreen) }
                assertEquals(LiveChoice.Window, on { state.choice })
            }
        }
        FakeRenderer().use { projector ->
            withLive(FakeScreens()) { state ->
                state.openFor(DeviceDescription.fetch(projector.location)!!)
                assertEquals(LiveWay.Slow, on { state.way })
                assertEquals(SecondScreen.TooLate, on { state.second })
                assertFalse(on { state.needsCode })
                on { state.choose(LiveChoice.SecondScreen) }
                assertEquals(LiveChoice.Window, on { state.choice })
            }
        }
    }

    @Test fun aSecondScreenBySystemOnlyOpensItsPanel() = Tv().use { tv ->
        var opened = 0
        val screens = FakeScreens(addsScreen = false, connectSecondScreen = { opened++ })
        withLive(screens) { state ->
            state.openFor(tv.renderer())
            assertEquals(SecondScreen.BySystem, on { state.second })
            assertTrue(on { state.needsCode })
            on { state.choose(LiveChoice.SecondScreen) }
            assertFalse(on { state.needsCode }, "the system asks for no code of ours")
            assertTrue(on { state.canStart })
            on { state.start() }
            assertEquals(1, opened)
            assertEquals(LivePhase.Choosing, on { state.phase })
            assertFalse("start" in screens.calls)
            screens.assertFree()
        }
    }

    @Test fun anotherScreenIsChosen() = Tv().use { tv ->
        val screens = FakeScreens(screens = listOf(1L, 2L))
        withLive(screens) { state ->
            state.openFor(tv.renderer())
            on { state.choose(LiveChoice.Part); state.chooseDisplay(2) }
            assertEquals(2, screens.outlines.size)
            assertTrue(screens.outlines.first().closed)
            assertEquals(2L, (screens.outlines.last().what as LiveWhat.Part).display)
        }
    }

    // ---- A phone: one choice, and the system asks what of the screen ------------------------------------

    private fun phone() = FakeScreens(choices = listOf(LiveChoice.Whole), addsScreen = false)

    @Test fun aPhoneAsksOnceAndGivesTheScreenBack() = Tv().use { tv ->
        val screens = phone()
        withLive(screens) { state ->
            state.openFor(tv.renderer())
            assertTrue(on { state.phone })
            assertEquals(LiveChoice.Whole, on { state.choice })
            on { state.typeCode("123456") }
            on { state.start() }
            waitFor("shown") { state.phase == LivePhase.Showing }
            assertEquals(1, screens.shared)
            assertTrue(screens.calls.indexOf("prepare") < screens.calls.indexOf("start"), "read before the user agreed")
            on { state.stop() }
            state.awaitStopped()
            screens.assertFree()
            assertEquals(1, screens.calls.count { it == "prepare" })
        }
    }

    @Test fun aPhoneThatMayNotShareStartsNothing() = Tv().use { tv ->
        val screens = phone().apply { shares = false }
        withLive(screens) { state ->
            state.openFor(tv.renderer())
            on { state.typeCode("123456") }
            on { state.start() }
            waitFor("the user was asked") { "prepare" in screens.calls }
            waitFor("nothing shared notice") { state.result == LiveResult.NothingShared }
            assertEquals(LivePhase.Choosing, on { state.phase })
            assertFalse("start" in screens.calls)
            assertEquals(emptyList(), tv.events.toList(), "the TV was asked")
            screens.assertFree()
        }
    }

    @Test fun aWrongCodeGivesThePhonesScreenBack() = Tv().use { tv ->
        val screens = phone()
        withLive(screens) { state ->
            state.openFor(tv.renderer())
            on { state.typeCode("654321") }
            on { state.start() }
            waitFor("said") { state.result == LiveResult.WrongCode }
            assertFalse("start" in screens.calls)
            screens.assertFree()
        }
    }

    // ---- With the rest of the app: a cast and a showing never both run ----------------------------------

    private class Platform(override val live: LiveScreens?) : BeamPlatform {
        val values = mutableMapOf<String, String>()
        override val settings = object : SettingsStore {
            override fun getString(key: String) = values[key]
            override fun putString(key: String, value: String) { values[key] = value }
        }
        override val systemLanguages = listOf("en")
        override suspend fun pickMedia(): MediaSource? = null
        @Composable override fun ProvideLanguage(language: String, content: @Composable () -> Unit) = content()
    }

    private fun withBeam(screens: FakeScreens?, test: (BeamState) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + main)
        val state = on { BeamState(Platform(screens), scope) }
        try { test(state) } finally { on { state.stop(); state.live?.giveWay() }; scope.cancel() }
    }

    private fun commands(tv: FakeRenderer) = tv.actions.map { it.first }.filter { !it.startsWith("Get") }

    private fun BeamState.showSlow() {
        val live = live!!
        live.openFor(on { selected!! })
        on { live.choose(LiveChoice.Whole); live.start() }
        waitFor("shown") { live.phase == LivePhase.Showing }
    }

    @Test fun aFileEndsAShowingOnTheSameTvAndPlays() = FakeRenderer(actionDelayMs = 100).use { tv ->
        val screens = FakeScreens()
        withBeam(screens) { state ->
            on { state.selected = DeviceDescription.fetch(tv.location) }
            state.showSlow()
            waitFor("the projector was told to play") { commands(tv).lastOrNull() == "Play" }
            val picture = tv.actions.first { it.first == "SetAVTransportURI" }.second
            assertTrue("video/mp2t" in picture)
            on { state.castMedia(BytesMedia("film.mp4", ByteArray(4096))) }
            assertNull(on { state.live!!.tv }, "the entry closes")
            assertFalse(on { state.live!!.busy })
            waitFor("the film") { state.cast?.media?.name == "film.mp4" }
            state.live!!.awaitStopped()
            screens.assertFree()
            Thread.sleep(500)
            assertEquals("Play", commands(tv).last(), "the showing's stop came after the film's play: ${commands(tv)}")
        }
    }

    @Test fun aShowingEndsACastOnTheSameTv() = FakeRenderer(actionDelayMs = 100).use { tv ->
        val screens = FakeScreens()
        withBeam(screens) { state ->
            on { state.selected = DeviceDescription.fetch(tv.location); state.castMedia(BytesMedia("film.mp4", ByteArray(4096))) }
            waitFor("the film") { state.cast != null }
            state.showSlow()
            assertNull(on { state.cast })
            Thread.sleep(1200)
            assertEquals("Play", commands(tv).last(), "commands: ${commands(tv)}")
            assertEquals(LivePhase.Showing, on { state.live!!.phase })
        }
    }

    @Test fun quittingStopsTheTv() = FakeRenderer().use { tv ->
        val screens = FakeScreens()
        withBeam(screens) { state ->
            on { state.selected = DeviceDescription.fetch(tv.location) }
            state.showSlow()
            waitFor("playing") { commands(tv).lastOrNull() == "Play" }
            on { state.stopBeforeExit() }
            assertEquals("Stop", commands(tv).last())
            screens.assertFree()
        }
    }

    @Test fun thePlayerOfAProjectorGetsThePicture() = FakeRenderer().use { tv ->
        withBeam(FakeScreens()) { state ->
            on { state.selected = DeviceDescription.fetch(tv.location) }
            state.showSlow()
            waitFor("asked to play") { commands(tv).lastOrNull() == "Play" }
            val url = Regex("<CurrentURI>(.*?)</CurrentURI>").find(tv.actions.first { it.first == "SetAVTransportURI" }.second)!!.groupValues[1]
            URI(url).toURL().openStream().use { assertEquals(0x47, it.read(), "an MPEG transport stream") }
        }
    }

    /** Release builds never use DevOnlyCodePairing; they offer the quick way only through safe ks-sync pairing. */
    @Test fun aReleaseBuildUsesSafePairingOnlyAndNeverDevOnlyCode() = Tv().use { tv ->
        // Without a safe pairer, release builds refuse DevOnlyCodePairing and fall back to Slow.
        withBeam(FakeScreens()) { state ->
            val live = state.live!!
            live.openFor(tv.renderer())
            assertEquals(LiveWay.Slow, on { live.way })
            assertFalse(on { live.needsCode }, "no code field")
            assertEquals(SecondScreen.TooLate, on { live.second })
            assertFalse(DevOnlyCodePairing.allowed)
            assertNull(DevOnlyCodePairing.create("123456"))
        }
        // With a safe LivePairer available, release builds offer the quick way without DevOnlyCodePairing.
        val fakePairer = object : com.ks.beam.core.live.LivePairer {
            override val available = true
            private val pairedIds = mutableSetOf<String>()
            override fun isPaired(tvId: String) = tvId in pairedIds
            override fun pairingFor(tvId: String) = if (tvId in pairedIds) DevOnlyCodePairing("123456") else null
            override fun pair(tv: Renderer, pin: String, deviceName: String): com.ks.beam.core.live.PairAttempt {
                return if (pin == "123456") {
                    pairedIds += tv.id
                    com.ks.beam.core.live.PairAttempt.Paired(DevOnlyCodePairing("123456"))
                } else com.ks.beam.core.live.PairAttempt.WrongCode
            }
            override fun forget(tvId: String) { pairedIds -= tvId }
        }
        val platform = object : BeamPlatform {
            override val live: LiveScreens = FakeScreens()
            override val livePairer = fakePairer
            override val settings = object : SettingsStore {
                private val values = mutableMapOf<String, String>()
                override fun getString(key: String) = values[key]
                override fun putString(key: String, value: String) { values[key] = value }
            }
            override val systemLanguages = listOf("en")
            override suspend fun pickMedia(): MediaSource? = null
            @Composable override fun ProvideLanguage(language: String, content: @Composable () -> Unit) = content()
        }
        val scope = CoroutineScope(SupervisorJob() + main)
        val state = on { BeamState(platform, scope) }
        try {
            val live = state.live!!
            live.openFor(tv.renderer())
            assertEquals(LiveWay.Quick, on { live.way })
            assertTrue(on { live.needsCode })
            on { live.choose(LiveChoice.Whole); live.typeCode("123456"); live.start() }
            waitFor("paired and shown") { live.phase == LivePhase.Showing }
            assertTrue(on { live.paired })
            on { live.stop() }
            live.awaitStopped()
            // Re-open the same TV: no code asked!
            live.openFor(tv.renderer())
            assertTrue(on { live.paired })
            assertFalse(on { live.needsCode })
            assertFalse(DevOnlyCodePairing.allowed)
        } finally {
            on { state.stop(); state.live?.giveWay() }
            scope.cancel()
        }
    }

    @Test fun aProjectorAlwaysUsesTheSlowWayEvenWhenSafePairingIsAvailable() = FakeRenderer().use { projector ->
        val fakePairer = object : com.ks.beam.core.live.LivePairer {
            override val available = true
            override fun isPaired(tvId: String) = false
            override fun pairingFor(tvId: String) = null
            override fun pair(tv: Renderer, pin: String, deviceName: String) = com.ks.beam.core.live.PairAttempt.WrongCode
            override fun forget(tvId: String) {}
        }
        val platform = object : BeamPlatform {
            override val live: LiveScreens = FakeScreens()
            override val livePairer = fakePairer
            override val settings = object : SettingsStore {
                override fun getString(key: String): String? = null
                override fun putString(key: String, value: String) {}
            }
            override val systemLanguages = listOf("en")
            override suspend fun pickMedia(): MediaSource? = null
            @Composable override fun ProvideLanguage(language: String, content: @Composable () -> Unit) = content()
        }
        val scope = CoroutineScope(SupervisorJob() + main)
        val state = on { BeamState(platform, scope) }
        try {
            val live = state.live!!
            val renderer = assertNotNull(DeviceDescription.fetch(projector.location))
            assertNull(renderer.livePort)
            live.openFor(renderer)
            assertEquals(LiveWay.Slow, on { live.way })
            assertFalse(on { live.needsCode })
            assertEquals(SecondScreen.TooLate, on { live.second })
            on { live.choose(LiveChoice.Whole); live.start() }
            waitFor("projector asked to play") { commands(projector).lastOrNull() == "Play" }
            val url = Regex("<CurrentURI>(.*?)</CurrentURI>").find(projector.actions.first { it.first == "SetAVTransportURI" }.second)!!.groupValues[1]
            URI(url).toURL().openStream().use { assertEquals(0x47, it.read(), "an MPEG transport stream") }
        } finally {
            on { state.stop(); state.live?.giveWay() }
            scope.cancel()
        }
    }

    @Test fun withoutAScreenSourceThereIsNoEntry() = withBeam(null) { assertNull(it.live) }

    @Test fun storeIsNotProbedAtConstructionAndTransientFailureCanBeRetried() = Tv().use { tv ->
        var probes = 0
        var shouldFail = true
        val fakePairer = object : com.ks.beam.core.live.LivePairer {
            override val available = true
            override fun isPaired(tvId: String) = false
            override fun pairingFor(tvId: String) = null
            override fun pair(tv: Renderer, pin: String, deviceName: String) = com.ks.beam.core.live.PairAttempt.WrongCode
            override fun forget(tvId: String) {}
        }
        val platform = object : BeamPlatform {
            override val live: LiveScreens = FakeScreens()
            override fun openLivePairer(): com.ks.beam.core.live.PairerStatus {
                probes++
                return if (shouldFail) com.ks.beam.core.live.PairerStatus.UnavailableNow("busy")
                else com.ks.beam.core.live.PairerStatus.Ready(fakePairer)
            }
            override val settings = object : SettingsStore {
                override fun getString(key: String): String? = null
                override fun putString(key: String, value: String) {}
            }
            override val systemLanguages = listOf("en")
            override suspend fun pickMedia(): MediaSource? = null
            @Composable override fun ProvideLanguage(language: String, content: @Composable () -> Unit) = content()
        }
        val scope = CoroutineScope(SupervisorJob() + main)
        val state = on { BeamState(platform, scope) }
        try {
            assertEquals(0, probes, "must not probe secure store during window construction")
            val live = state.live!!
            live.openFor(tv.renderer())
            assertEquals(1, probes)
            assertTrue(on { live.storeUnavailable })
            assertEquals(LiveWay.Slow, on { live.way })
            assertFalse(on { live.needsCode }, "store unavailable must never ask for a pairing code")

            shouldFail = false
            on { live.retryStore() }
            waitFor("retried to quick way") { live.way == LiveWay.Quick && !live.storeUnavailable }
            assertEquals(2, probes)
        } finally {
            on { state.stop(); state.live?.giveWay(); state.live?.awaitStopped() }
            scope.cancel()
        }
    }

    @Test fun unavailableStoreNeverFallsBackToDevCodePairing() {
        assertFalse(
            LiveState.resolveAllowQuick(
                quickAllowed = null,
                status = com.ks.beam.core.live.PairerStatus.UnavailableNow("busy"),
                devAllowed = true,
            ),
            "DEV builds must behave like prod (watch-only, no code field) when the secure store is unavailable",
        )
        assertTrue(
            LiveState.resolveAllowQuick(
                quickAllowed = null,
                status = com.ks.beam.core.live.PairerStatus.Never,
                devAllowed = true,
            ),
        )
    }

    @Test fun singleWrongCodeKeepsPairingAndSecondDropsIt() = Tv().use { tv ->
        val pairedIds = mutableSetOf(tv.renderer().id)
        val forgotten = mutableListOf<String>()
        val fakePairer = object : com.ks.beam.core.live.LivePairer {
            override val available = true
            override fun isPaired(tvId: String) = tvId in pairedIds
            override fun pairingFor(tvId: String) = DevOnlyCodePairing("999999")
            override fun pair(tv: Renderer, pin: String, deviceName: String) = com.ks.beam.core.live.PairAttempt.WrongCode
            override fun forget(tvId: String) {
                pairedIds -= tvId
                forgotten += tvId
            }
        }
        val scope = CoroutineScope(SupervisorJob() + main)
        val live = LiveState(FakeScreens(), scope, pairer = fakePairer)
        try {
            live.openFor(tv.renderer())
            assertTrue(on { live.paired })
            // First WrongCode keeps the pairing with a retry-once sentence (no code field shown).
            on { live.choose(LiveChoice.Whole); live.start() }
            waitFor("first not accepted") { live.result == LiveResult.NotAccepted && live.phase == LivePhase.Choosing }
            assertTrue(on { live.paired })
            assertTrue(forgotten.isEmpty())
            // Second rejection drops the saved pairing and asks for the TV's current code with forgotten wording.
            on { live.start() }
            waitFor("second rejection forgotten") { live.result == LiveResult.PairingForgotten && !live.paired && live.needsCode }
            waitFor("forgotten off main thread") { forgotten.isNotEmpty() }
            assertEquals(listOf(tv.renderer().id), forgotten)
        } finally {
            on { live.giveWay(); live.awaitStopped() }
            scope.cancel()
        }
    }

    @Test fun everyEndHasItsOwnSentence() {
        assertEquals(LiveResult.entries.size, LiveResult.entries.map { liveSentence(it).key }.toSet().size)
    }

    @Test fun movingThePartWhileStartingUsesTheNewestArea() = Tv().use { tv ->
        val screens = FakeScreens()
        val startArea = LiveArea(10.0, 20.0, 400.0, 225.0)
        val movedArea = LiveArea(120.0, 80.0, 500.0, 280.0)
        val source = object : com.ks.beam.core.live.ScreenSource by screens.source {
            override fun start(what: LiveWhat, sink: com.ks.beam.core.live.LiveSink) = screens.source.start(what, sink)
        }
        val started = java.util.concurrent.atomic.AtomicReference<LiveWhat?>(null)
        val cast = com.ks.beam.core.live.LiveCast(
            tv.renderer(),
            object : com.ks.beam.core.live.ScreenSource by source {
                override fun start(what: LiveWhat, sink: com.ks.beam.core.live.LiveSink): com.ks.beam.core.live.LiveCapture {
                    started.set(what)
                    return source.start(what, sink)
                }
            },
            LiveWhat.Part(1L, startArea),
            LiveWay.Quick,
            "Test Mac",
            DevOnlyCodePairing("123456"),
        )
        cast.move(movedArea)
        cast.start()
        waitFor("capture started") { started.get() != null }
        assertEquals(LiveWhat.Part(1L, movedArea), started.get())
        cast.close()
        cast.awaitClosed(3000)
    }

    @Test fun awaitClosedWaitsForAsyncCaptureEnd() = Tv().use { tv ->
        val asyncEnded = java.util.concurrent.atomic.AtomicBoolean(false)
        val ready = java.util.concurrent.CountDownLatch(1)
        val asyncSource = object : com.ks.beam.core.live.ScreenSource {
            override fun permitted() = true
            override fun askPermission() {}
            override fun canAddScreen() = false
            override fun windows() = emptyList<LiveWindow>()
            override fun displays() = listOf(1L)
            override fun start(what: LiveWhat, sink: com.ks.beam.core.live.LiveSink): com.ks.beam.core.live.LiveCapture {
                ready.countDown()
                return object : com.ks.beam.core.live.LiveCapture {
                    override fun requestKeyframe() {}
                    override fun move(area: LiveArea) {}
                    override fun close() {
                        Thread {
                            Thread.sleep(200)
                            asyncEnded.set(true)
                            sink.ended(LiveEnd.Stopped)
                        }.start()
                    }
                }
            }
        }
        val cast = com.ks.beam.core.live.LiveCast(
            tv.renderer(), asyncSource, LiveWhat.Whole(1L), LiveWay.Quick, "Test Mac", DevOnlyCodePairing("123456"),
        )
        cast.start()
        assertTrue(ready.await(3, java.util.concurrent.TimeUnit.SECONDS))
        cast.close()
        cast.awaitClosed(3000)
        assertTrue(asyncEnded.get(), "awaitClosed returned before async capture finished")
    }

    @Test fun theFrameStaysOnTheScreen() {
        val size = LiveSize(1440.0, 900.0)
        val first = LiveState.firstPart(size)
        assertEquals(16.0 / 9, first.width / first.height, 0.001)
        assertEquals(first, first.inside(size))
        assertEquals(LiveArea(1280.0, 810.0, 160.0, 90.0), LiveArea(5000.0, 5000.0, 1.0, 1.0).inside(size))
        assertEquals(LiveArea(0.0, 0.0, 1440.0, 900.0), LiveArea(-10.0, -10.0, 9999.0, 9999.0).inside(size))
        LiveState.firstPart(LiveSize(100.0, 60.0)) // a display smaller than the least frame
    }

    /** A connection that can be cut. */
    private class Wire(private val to: Int) : AutoCloseable {
        private val server = ServerSocket(0, 5, InetAddress.getLoopbackAddress())
        private val sockets = CopyOnWriteArrayList<Socket>()
        val port: Int get() = server.localPort

        init {
            run {
                while (true) {
                    val a = server.accept()
                    val b = Socket(InetAddress.getLoopbackAddress(), to)
                    sockets += a; sockets += b
                    run { a.getInputStream().copyTo(b.getOutputStream()) }
                    run { b.getInputStream().copyTo(a.getOutputStream()) }
                }
            }
        }

        private fun run(block: () -> Unit) = Thread { runCatching(block) }.apply { isDaemon = true }.start()
        fun cut() { sockets.forEach { it.close() }; sockets.clear() }
        override fun close() { server.close(); cut() }
    }
}
