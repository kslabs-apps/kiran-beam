package com.ks.beam.ui

import androidx.compose.runtime.Composable
import com.ks.beam.core.BytesMedia
import com.ks.beam.core.DeviceDescription
import com.ks.beam.core.FakeRenderer
import com.ks.beam.core.FakeSsdpResponder
import com.ks.beam.core.MediaSource
import com.ks.beam.core.Renderer
import com.ks.beam.core.RendererFinder
import com.ks.beam.core.SsdpDiscovery
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** A cast starts quickly: the last TV is chosen at once, and nothing waits for another device (specs/casting.md). */
class FastStartTest {
    private class TestPlatform(saved: Map<String, String> = emptyMap()) : BeamPlatform {
        val values = saved.toMutableMap()
        override val settings = object : SettingsStore {
            override fun getString(key: String) = values[key]
            override fun putString(key: String, value: String) { values[key] = value }
        }
        override val systemLanguages = listOf("en")
        override suspend fun pickMedia(): MediaSource? = null
        @Composable override fun ProvideLanguage(language: String, content: @Composable () -> Unit) = content()
    }

    private val loopback = InetAddress.getLoopbackAddress()
    private fun finder(ssdp: FakeSsdpResponder) =
        RendererFinder(SsdpDiscovery(target = ssdp.address, interfaceAddresses = { listOf(loopback) }))

    private fun waitFor(ms: Long = 10_000, check: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (check()) return true; Thread.sleep(10) }
        return false
    }

    /** Runs [test] with a state whose scope has one thread, as the interface's has. */
    private fun withState(platform: BeamPlatform, finder: RendererFinder = RendererFinder(), test: (BeamState) -> Unit) {
        val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + main)
        try { test(BeamState(platform, scope, finder)) } finally { scope.cancel(); main.close() }
    }

    private fun remembered(id: String, tv: FakeRenderer) = mapOf("lastRendererId" to id, "lastRenderer" to tv.location)

    @Test fun theLastTvIsChosenWhileTheSearchStillRuns() {
        FakeRenderer().use { tv ->
            // It does not answer the search at all: only its saved address leads to it.
            FakeSsdpResponder(emptyList()).use { ssdp ->
                withState(TestPlatform(remembered("uuid:1234-abcd", tv)), finder(ssdp)) { state ->
                    state.search()
                    assertTrue(waitFor(1500) { state.selected != null }, "the last TV was not chosen at once")
                    assertTrue(state.searching, "it was chosen only when the search ended")
                    assertTrue(waitFor { !state.searching })
                    assertEquals("Living Room TV", state.selected?.name)
                    assertEquals(1, state.renderers.size)
                }
            }
        }
    }

    @Test fun anotherDeviceAtTheSavedAddressIsNotTakenForTheLastTv() {
        FakeRenderer(id = "uuid:another").use { other ->
            FakeSsdpResponder(emptyList()).use { ssdp ->
                withState(TestPlatform(remembered("uuid:1234-abcd", other)), finder(ssdp)) { state ->
                    state.search()
                    assertTrue(waitFor { !state.searching })
                    assertEquals(null, state.selected)
                    assertTrue(state.renderers.isEmpty())
                }
            }
        }
    }

    @Test fun theLastTvAtANewAddressIsFoundByTheSearch() {
        val gone = FakeRenderer().apply { close() }
        FakeRenderer().use { tv ->
            FakeSsdpResponder(tv.location).use { ssdp ->
                withState(TestPlatform(mapOf("lastRendererId" to "uuid:1234-abcd", "lastRenderer" to gone.location)), finder(ssdp)) { state ->
                    state.search()
                    assertTrue(waitFor { !state.searching })
                    assertEquals(tv.location, state.selected?.location)
                }
            }
        }
    }

    @Test fun aTvTheUserChoseIsKeptWhenTheLastOneAnswers() {
        FakeRenderer(descriptionDelayMs = 400).use { last ->
            FakeRenderer(id = "uuid:chosen").use { chosen ->
                FakeSsdpResponder(listOf("uuid:chosen" to chosen.location)).use { ssdp ->
                    withState(TestPlatform(remembered("uuid:1234-abcd", last)), finder(ssdp)) { state ->
                        state.search()
                        assertTrue(waitFor { state.renderers.any { it.id == "uuid:chosen" } })
                        state.selected = state.renderers.first { it.id == "uuid:chosen" }
                        assertTrue(waitFor { !state.searching })
                        assertEquals(2, state.renderers.size)
                        assertEquals("uuid:chosen", state.selected?.id)
                    }
                }
            }
        }
    }

    @Test fun aSlowDeviceDoesNotHoldUpTheOthers() {
        FakeRenderer(id = "uuid:slow", descriptionDelayMs = 1200).use { slow ->
            FakeRenderer(id = "uuid:quick").use { quick ->
                FakeSsdpResponder(listOf("uuid:slow" to slow.location, "uuid:quick" to quick.location)).use { ssdp ->
                    val start = System.nanoTime()
                    val found = CopyOnWriteArrayList<Pair<Renderer, Long>>()
                    finder(ssdp).find(timeoutMs = 600) { found += it to (System.nanoTime() - start) / 1_000_000 }
                    // Both are found, the slow one although it answers after the search has ended.
                    assertEquals(listOf("uuid:quick", "uuid:slow"), found.map { it.first.id })
                    assertTrue(found[0].second < 900, "the quick TV came after ${found[0].second} ms")
                }
            }
        }
    }

    private fun commands(tv: FakeRenderer) = tv.actions.map { it.first }.filter { !it.startsWith("Get") }

    private fun replaceACast(first: FakeRenderer, second: FakeRenderer): Long {
        var took = 0L
        val platform = TestPlatform()
        withState(platform) { state ->
            state.selected = assertNotNull(DeviceDescription.fetch(first.location))
            state.castMedia(BytesMedia("first.mp4", ByteArray(4096)))
            assertTrue(waitFor { state.cast?.media?.name == "first.mp4" }, "first cast: ${state.error}")
            if (second !== first) state.selected = assertNotNull(DeviceDescription.fetch(second.location))
            val start = System.nanoTime()
            state.castMedia(BytesMedia("second.mp4", ByteArray(4096)))
            assertTrue(waitFor(15_000) { state.cast?.media?.name == "second.mp4" }, "second cast: ${state.error}")
            took = (System.nanoTime() - start) / 1_000_000
            assertEquals(second.location, platform.values["lastRenderer"], "the TV of the last cast is remembered")
        }
        return took
    }

    @Test fun replacingACastStopsTheTvOnce() = FakeRenderer(actionDelayMs = 300).use { tv ->
        val took = replaceACast(tv, tv)
        println("Replacing a cast on a TV that takes 300 ms per action: $took ms")
        assertEquals(listOf("Stop", "SetAVTransportURI", "Play", "Stop", "SetAVTransportURI", "Play"), commands(tv))
    }

    @Test fun aStopTheTvRefusedIsSentAgain() = FakeRenderer(faultFor = mapOf("Stop" to 701)).use { tv ->
        replaceACast(tv, tv)
        assertEquals(listOf("Stop", "SetAVTransportURI", "Play", "Stop", "Stop", "SetAVTransportURI", "Play"), commands(tv))
    }

    @Test fun movingToAnotherTvDoesNotWaitForTheFirst() {
        FakeRenderer(actionDelayMs = 1000).use { slow ->
            FakeRenderer(id = "uuid:second").use { second ->
                val took = replaceACast(slow, second)
                assertTrue(took < 900, "the second TV waited $took ms for the first")
                assertTrue(waitFor { commands(slow).last() == "Stop" }, "the first TV was not stopped")
                assertEquals(listOf("Stop", "SetAVTransportURI", "Play"), commands(second))
            }
        }
    }
}
