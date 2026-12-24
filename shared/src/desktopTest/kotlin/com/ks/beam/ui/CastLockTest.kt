package com.ks.beam.ui

import androidx.compose.runtime.Composable
import com.ks.beam.core.BytesMedia
import com.ks.beam.core.DeviceDescription
import com.ks.beam.core.FakeRenderer
import com.ks.beam.core.MediaSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.cancel
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** A cast takes the platform's lock once, reports changes to it and closes it when it stops. */
class CastLockTest {
    private class TestPlatform : BeamPlatform {
        val taken = AtomicInteger()
        val changes = AtomicInteger()
        val closed = AtomicInteger()
        var session: CastSession? = null
        private val values = mutableMapOf<String, String>()
        override val settings = object : SettingsStore {
            override fun getString(key: String) = values[key]
            override fun putString(key: String, value: String) { values[key] = value }
        }
        override val systemLanguages = listOf("en")
        override suspend fun pickMedia(): MediaSource = BytesMedia("clip.mp4", ByteArray(4096))
        override fun castLock(session: CastSession): CastLock {
            taken.incrementAndGet()
            this.session = session
            return object : CastLock {
                override fun changed() { changes.incrementAndGet() }
                override fun close() { closed.incrementAndGet() }
            }
        }
        @Composable override fun ProvideLanguage(language: String, content: @Composable () -> Unit) = content()
    }

    private fun waitFor(check: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < end) { if (check()) return true; Thread.sleep(50) }
        return false
    }

    @Test fun castHoldsTheLockUntilStop() {
        FakeRenderer().use { tv ->
            val platform = TestPlatform()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val state = BeamState(platform, scope)
                state.selected = assertNotNull(DeviceDescription.fetch(tv.location))
                state.chooseFileAndCast()
                assertTrue(waitFor { state.cast != null }, "cast did not start: ${state.error}")
                assertEquals(1, platform.taken.get())
                assertEquals(0, platform.closed.get())

                val session = assertNotNull(platform.session)
                assertEquals("clip.mp4", session.title)
                assertEquals("Living Room TV", session.rendererName)
                assertTrue(waitFor { platform.changes.get() > 0 }, "no change reported while polling")

                session.togglePlay() // what the OS controls call
                assertTrue(waitFor { tv.actions.any { it.first == "Pause" } }, "pause from the session did not reach the TV")

                session.stop()
                assertEquals(1, platform.closed.get())
                assertEquals(null, state.cast)
            } finally {
                scope.cancel()
            }
        }
    }

    @Test fun aFileGivenBeforeATvIsChosenWaitsThenCasts() {
        FakeRenderer().use { tv ->
            val platform = TestPlatform()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val state = BeamState(platform, scope)
                state.castMedia(BytesMedia("dropped.mp4", ByteArray(4096)))
                assertEquals("dropped.mp4", state.pendingMedia?.name)
                assertEquals(null, state.cast)
                state.selected = assertNotNull(DeviceDescription.fetch(tv.location))
                assertTrue(waitFor { state.cast != null }, "the waiting file was not cast: ${state.error}")
                assertEquals("dropped.mp4", state.cast?.media?.name)
                assertEquals(null, state.pendingMedia)
                state.stop()
            } finally {
                scope.cancel()
            }
        }
    }

    // issue: BM-006
    @Test fun aFileThatCannotBeOpenedIsReported() = runBlocking {
        val state = BeamState(TestPlatform(), CoroutineScope(Dispatchers.Default))
        state.castFrom { throw SecurityException("no access") }
        assertEquals(BeamError.Unreadable, state.error)
        state.error = null
        state.castFrom { null } // the picker was closed without a choice
        assertEquals(null, state.error)
    }

    @Test fun anUnsupportedFileIsRefused() {
        val state = BeamState(TestPlatform(), CoroutineScope(Dispatchers.Default))
        state.castMedia(BytesMedia("notes.txt", ByteArray(10), mimeType = "text/plain"))
        assertEquals(BeamError.Unsupported, state.error)
        assertEquals(null, state.pendingMedia)
    }

    @Test fun aSecondFileReplacesTheRunningCast() {
        FakeRenderer().use { tv ->
            val platform = TestPlatform()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val state = BeamState(platform, scope)
                state.selected = assertNotNull(DeviceDescription.fetch(tv.location))
                state.castMedia(BytesMedia("first.mp4", ByteArray(4096)))
                assertTrue(waitFor { state.cast?.media?.name == "first.mp4" }, "first cast: ${state.error}")
                state.castMedia(BytesMedia("second.mp4", ByteArray(4096)))
                assertTrue(waitFor { state.cast?.media?.name == "second.mp4" }, "second cast did not start: ${state.error}")
                Thread.sleep(1500) // the first cast's stop runs on its own thread
                val last = tv.actions.map { it.first }.filter { it != "GetPositionInfo" && it != "GetTransportInfo" && it != "GetVolume" }
                assertEquals("Play", last.last(), "the TV's last command was ${last.takeLast(4)}")
                // The first cast's "stop" reaches the TV before the second file, never after it.
                val afterSecond = last.drop(last.lastIndexOf("SetAVTransportURI"))
                assertTrue("Stop" !in afterSecond, "a Stop reached the TV after the second file: $afterSecond")
                assertEquals(null, state.error)
            } finally {
                scope.cancel()
            }
        }
    }

    private fun whileCasting(restAfterPauseMs: Long, restAfterEndMs: Long, test: (BeamState, FakeRenderer, CastSession) -> Unit) {
        FakeRenderer().use { tv ->
            val platform = TestPlatform()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val state = BeamState(platform, scope, restAfterPauseMs = restAfterPauseMs, restAfterEndMs = restAfterEndMs)
                state.selected = assertNotNull(DeviceDescription.fetch(tv.location))
                state.chooseFileAndCast()
                assertTrue(waitFor { platform.session != null && state.cast != null }, "cast did not start: ${state.error}")
                test(state, tv, platform.session!!)
            } finally {
                scope.cancel()
            }
        }
    }

    // issue: BM-008
    @Test fun theDeviceMayRestAfterTheEndOfTheFile() = listOf("PAUSED_PLAYBACK", "STOPPED").forEach { atEnd ->
        whileCasting(restAfterPauseMs = 60_000, restAfterEndMs = 1_500) { _, tv, session ->
            Thread.sleep(2_500) // longer than the rest time: a TV that plays keeps the device awake
            assertTrue(session.keepAwake, "playing")
            tv.finish(atEnd)
            assertTrue(waitFor { !session.keepAwake }, "still awake after the end ($atEnd)")
            session.seekTo(0) // a control wakes it at once
            assertTrue(session.keepAwake, "after a control")
        }
    }

    // issue: BM-008
    @Test fun theDeviceMayRestAfterALongPauseAndWakesWhenTheTvPlaysAgain() =
        whileCasting(restAfterPauseMs = 1_500, restAfterEndMs = 100) { _, tv, session ->
            session.togglePlay()
            assertTrue(waitFor { tv.transportState == "PAUSED_PLAYBACK" })
            assertTrue(session.keepAwake, "a short pause counts as playing")
            assertTrue(waitFor { !session.keepAwake }, "still awake after a long pause")
            tv.finish("PLAYING") // the TV's own remote
            assertTrue(waitFor { session.keepAwake }, "the TV plays again")
        }

    // issue: BM-010
    @Test fun aTvThatPlaysButReportsStoppedKeepsTheDeviceAwake() =
        whileCasting(restAfterPauseMs = 60_000, restAfterEndMs = 1_500) { state, tv, session ->
            tv.playWhileReportingStopped()
            Thread.sleep(5_000) // longer than the rest time and several answers
            assertTrue(session.keepAwake, "the position moves, so the TV plays")
            assertTrue(state.playing, "shown as paused although it plays")
        }

    // issue: BM-008
    @Test fun theDeviceMayRestWhenTheTvIsSwitchedOff() =
        whileCasting(restAfterPauseMs = 1_500, restAfterEndMs = 100) { _, tv, session ->
            tv.close()
            assertTrue(waitFor { !session.keepAwake }, "still awake for a TV that is gone")
        }
}
