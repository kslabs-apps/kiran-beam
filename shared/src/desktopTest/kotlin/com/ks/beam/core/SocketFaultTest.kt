package com.ks.beam.core

import com.ks.beam.core.ledger.LocalLedger
import com.ks.beam.core.receiver.RendererServer
import com.ks.beam.ui.SettingsStore
import com.ks.utility.journal.EventCode
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// issue: BM-018, BM-019
class SocketFaultTest {
    private val loopback = InetAddress.getLoopbackAddress()

    private class MemorySettings : SettingsStore {
        private val map = mutableMapOf<String, String>()
        override fun getString(key: String): String? = map[key]
        override fun putString(key: String, value: String) { map[key] = value }
        override fun remove(key: String) { map.remove(key) }
    }

    private fun withUncaughtCapture(block: (uncaught: CopyOnWriteArrayList<Throwable>) -> Unit) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        val captured = CopyOnWriteArrayList<Throwable>()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            if (thread.name.startsWith("ks-beam-")) captured += error
        }
        try {
            block(captured)
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
    }

    @Test fun rendererServerSurvivesPeerResetAndAnswersNextRequest() = withUncaughtCapture { uncaught ->
        val dir = Files.createTempDirectory("beam-renderer-rst-")
        try {
            val ledger = LocalLedger(dir, MemorySettings(), version = "1.9.1", platform = "macos")
            val faulted = CountDownLatch(1)
            RendererServer(
                "TV",
                "uuid:rst",
                RecordingTarget(),
                loopback,
                soTimeoutMs = 250,
                onFault = { code ->
                    ledger.recordFault(code)
                    faulted.countDown()
                },
            ).use { server ->
                // Abrupt TCP RST mid-request before reply head.
                Socket().use { s ->
                    s.setSoLinger(true, 0)
                    s.connect(InetSocketAddress(loopback, server.port), 1_000)
                    s.getOutputStream().write("GET /desc.xml HTTP/1.1\r\nHost: localhost\r\n".toByteArray())
                    s.getOutputStream().flush()
                }
                assertTrue(faulted.await(3, TimeUnit.SECONDS), "expected fault callback on peer reset")
                Thread.sleep(100)
                assertTrue(uncaught.isEmpty(), "uncaught thread exceptions: $uncaught")

                // Server must still answer the very next request cleanly.
                val code = (URL(server.location).openConnection() as HttpURLConnection).responseCode
                assertEquals(200, code)
                assertTrue(ledger.faultEntries().isNotEmpty(), "fault-journal.jsonl must contain recorded fault")
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun rendererServerSurvivesSilentTimeoutAndAnswersNextRequest() = withUncaughtCapture { uncaught ->
        val dir = Files.createTempDirectory("beam-renderer-to-")
        try {
            val ledger = LocalLedger(dir, MemorySettings(), version = "1.9.1", platform = "macos")
            val faulted = CountDownLatch(1)
            RendererServer(
                "TV",
                "uuid:to",
                RecordingTarget(),
                loopback,
                soTimeoutMs = 200,
                onFault = { code ->
                    ledger.recordFault(code)
                    faulted.countDown()
                },
            ).use { server ->
                // Hold connection open and send nothing past socket timeout.
                Socket().use { s ->
                    s.connect(InetSocketAddress(loopback, server.port), 1_000)
                    assertTrue(faulted.await(3, TimeUnit.SECONDS), "expected fault callback on silent socket timeout")
                }
                Thread.sleep(100)
                assertTrue(uncaught.isEmpty(), "uncaught thread exceptions: $uncaught")

                val code = (URL(server.location).openConnection() as HttpURLConnection).responseCode
                assertEquals(200, code)
                val entries = ledger.faultEntries()
                assertTrue(entries.any { it.code == EventCode.ShellHelperTimeout }, "expected timeout fault in $entries")
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun mediaServerSurvivesSilentTimeoutAndPeerResetAndAnswersNextRequest() = withUncaughtCapture { uncaught ->
        val dir = Files.createTempDirectory("beam-media-fault-")
        try {
            val ledger = LocalLedger(dir, MemorySettings(), version = "1.9.1", platform = "macos")
            val timeoutFaulted = CountDownLatch(1)
            val resetFaulted = CountDownLatch(1)
            val bytes = ByteArray(16_384) { (it % 127).toByte() }
            MediaServer(
                loopback,
                soTimeoutMs = 200,
                onFault = { code ->
                    ledger.recordFault(code)
                    if (code == EventCode.ShellHelperTimeout) timeoutFaulted.countDown() else resetFaulted.countDown()
                },
            ).use { server ->
                val url = server.publish(BytesMedia("clip.mp4", bytes))

                // 1) Silent socket held past timeout.
                Socket().use { s ->
                    s.connect(InetSocketAddress(loopback, server.port), 1_000)
                    assertTrue(timeoutFaulted.await(3, TimeUnit.SECONDS), "expected timeout fault on silent MediaServer socket")
                }

                // 2) Peer reset before reply head completes.
                Socket().use { s ->
                    s.setSoLinger(true, 0)
                    s.connect(InetSocketAddress(loopback, server.port), 1_000)
                    s.getOutputStream().write("GET /m/partial HTTP/1.1\r\n".toByteArray())
                    s.getOutputStream().flush()
                }
                assertTrue(resetFaulted.await(3, TimeUnit.SECONDS), "expected reset fault on MediaServer peer reset")
                Thread.sleep(100)
                assertTrue(uncaught.isEmpty(), "uncaught thread exceptions: $uncaught")

                // 3) Next request must serve the exact bytes cleanly.
                val fetched = URL(url).openStream().use { it.readBytes() }
                assertTrue(bytes.contentEquals(fetched), "MediaServer must keep serving valid bytes after faults")
                val entries = ledger.faultEntries()
                assertTrue(entries.any { it.code == EventCode.ShellHelperTimeout }, "missing timeout fault: $entries")
                assertTrue(entries.any { it.code != EventCode.ShellHelperTimeout }, "missing reset fault: $entries")
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
