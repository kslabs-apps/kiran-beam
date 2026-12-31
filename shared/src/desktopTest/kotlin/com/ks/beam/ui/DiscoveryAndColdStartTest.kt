package com.ks.beam.ui

import androidx.compose.runtime.Composable
import com.ks.beam.core.DeviceDescription
import com.ks.beam.core.FakeRenderer
import com.ks.beam.core.MediaSource
import com.ks.beam.core.RendererFinder
import com.ks.beam.core.SsdpBackoff
import com.ks.beam.core.SsdpDiscovery
import com.ks.beam.core.receiver.ReceiverRetry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Regression tests for Mac Local Network auto-retry and TV cold-start receiver recovery. */
class DiscoveryAndColdStartTest {
    private val main = Executors.newSingleThreadExecutor { r -> Thread(r, "test-main").apply { isDaemon = true } }.asCoroutineDispatcher()
    private fun <T> on(block: () -> T): T = runBlocking { withContext(main) { block() } }

    private fun waitFor(what: String, ms: Long = 10_000, check: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (on(check)) return; Thread.sleep(10) }
        throw AssertionError("not in $ms ms: $what")
    }

    // issue: BM-016
    @Test fun macWindowFocusRetriesImmediatelyAfterLocalNetworkIsGranted() {
        FakeRenderer().use { tv ->
        var allowed = false
        val platform = object : BeamPlatform {
            override val networkHelp = NetworkHelp.MacLocalNetwork
            override val extraRenderers: List<String> get() = if (allowed) listOf(tv.location) else emptyList()
            override val settings = object : SettingsStore {
                override fun getString(key: String): String? = null
                override fun putString(key: String, value: String) {}
            }
            override val systemLanguages = listOf("en")
            override suspend fun pickMedia(): MediaSource? = null
            @Composable override fun ProvideLanguage(language: String, content: @Composable () -> Unit) = content()
        }
        val scope = CoroutineScope(SupervisorJob() + main)
        val deadPort = java.net.ServerSocket(0).use { it.localPort }
        val noMulticast = RendererFinder(
            SsdpDiscovery(
                target = java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), deadPort),
                interfaceAddresses = { listOf(java.net.InetAddress.getLoopbackAddress()) },
            ),
        )
        val state = on { BeamState(platform, scope, finder = noMulticast, searchAgainAfterMs = 60_000L, searchRepeats = 0) }
        try {
            on { state.search() }
            waitFor("initial empty search done") { !state.searching && state.nothingFound }
            assertTrue(on { state.renderers.isEmpty() })

            // Simulate user turning on Local Network in System Settings and returning to Kiran Beam.
            allowed = true
            on { state.onWindowFocused() }
            waitFor("TV discovered on focus") { state.renderers.any { it.id == DeviceDescription.fetch(tv.location)?.id } }
            assertFalse(on { state.nothingFound })
            assertNotNull(on { state.selected })
        } finally {
            on { state.stop() }
            scope.cancel()
        }
        }
    }

    // issue: BM-017
    @Test fun tvReceiverRetryRecoversWhenLanAppearsAfterColdStart() {
        val states = CopyOnWriteArrayList<Boolean>()
        val attempts = AtomicInteger(0)
        val closes = AtomicInteger(0)
        var lanUp = false
        val retry = ReceiverRetry(
            tryStart = {
                attempts.incrementAndGet()
                if (lanUp) AutoCloseable { closes.incrementAndGet() } else null
            },
            onState = { states += it },
            runAsync = { it() },
        )

        retry.ensureStarted()
        assertFalse(retry.isRunning)
        assertEquals(listOf(false), states.toList())

        lanUp = true
        retry.ensureStarted()
        assertTrue(retry.isRunning)
        assertEquals(listOf(false, true), states.toList())

        // Idempotent once running.
        retry.ensureStarted()
        assertEquals(2, attempts.get())

        val handle = assertNotNull(retry.stop())
        handle.close()
        assertEquals(1, closes.get())
        // Stays stopped after shutdown.
        retry.ensureStarted()
        assertEquals(2, attempts.get())
    }

    @Test fun ssdpBackoffRampsAndStopsWhenUnfocusedOrDevicesFound() {
        assertEquals(2_000L, SsdpBackoff.nextDelayMs(0, hasDevices = false, windowFocused = true))
        assertEquals(5_000L, SsdpBackoff.nextDelayMs(1, hasDevices = false, windowFocused = true))
        assertEquals(5_000L, SsdpBackoff.nextDelayMs(2, hasDevices = false, windowFocused = true))
        assertEquals(15_000L, SsdpBackoff.nextDelayMs(3, hasDevices = false, windowFocused = true))
        assertEquals(15_000L, SsdpBackoff.nextDelayMs(10, hasDevices = false, windowFocused = true))
        assertEquals(null, SsdpBackoff.nextDelayMs(0, hasDevices = true, windowFocused = true))
        assertEquals(null, SsdpBackoff.nextDelayMs(0, hasDevices = false, windowFocused = false))
    }

    @Test fun beamStateBackoffStopsWhenWindowLosesFocus() {
        val platform = object : BeamPlatform {
            override val settings = object : SettingsStore {
                override fun getString(key: String): String? = null
                override fun putString(key: String, value: String) {}
            }
            override val systemLanguages = listOf("en")
            override suspend fun pickMedia(): MediaSource? = null
            @Composable override fun ProvideLanguage(language: String, content: @Composable () -> Unit) = content()
        }
        val scope = CoroutineScope(SupervisorJob() + main)
        val noMulticast = RendererFinder(SsdpDiscovery(interfaceAddresses = { emptyList() }))
        val state = on { BeamState(platform, scope, finder = noMulticast, searchAgainAfterMs = 5_000L, searchRepeats = 10) }
        try {
            assertEquals(2_000L, on { state.nextRetryDelayMs(10) })
            assertEquals(5_000L, on { state.nextRetryDelayMs(9) })
            assertEquals(15_000L, on { state.nextRetryDelayMs(7) })
            on { state.onWindowFocusChanged(false) }
            assertEquals(null, on { state.nextRetryDelayMs(10) })
            on { state.onWindowFocusChanged(true) }
            assertEquals(2_000L, on { state.nextRetryDelayMs(10) })
        } finally {
            on { state.stop() }
            scope.cancel()
        }
    }
}
