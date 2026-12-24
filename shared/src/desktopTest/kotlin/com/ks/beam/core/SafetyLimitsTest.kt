package com.ks.beam.core

import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Security limits for device description, SOAP control responses, and SSDP LOCATION host (Spec 02 §3). */
class SafetyLimitsTest {
    private val loopback = InetAddress.getLoopbackAddress()

    /** Pads [base] XML with a comment so its UTF-8 encoding is exactly [targetBytes] long. */
    private fun padXmlTo(base: String, targetBytes: Int): ByteArray {
        val raw = base.toByteArray(Charsets.UTF_8)
        val overhead = "<!---->".toByteArray(Charsets.UTF_8).size
        val fillLen = targetBytes - raw.size - overhead
        check(fillLen >= 0) { "Base XML (${raw.size} B) exceeds target ($targetBytes B)" }
        val padded = base + "<!--" + "x".repeat(fillLen) + "-->"
        return padded.toByteArray(Charsets.UTF_8).also { check(it.size == targetBytes) }
    }

    private fun withServer(setup: (HttpServer) -> Unit, block: (Int) -> Unit) {
        val server = HttpServer.create(InetSocketAddress(loopback, 0), 0)
        setup(server)
        server.start()
        try {
            block(server.address.port)
        } finally {
            server.stop(0)
        }
    }

    private fun rendererAt(port: Int) = Renderer(
        id = "uuid:limit-test",
        name = "Limit Test TV",
        manufacturer = "Test",
        model = "T1",
        avTransportUrl = "http://127.0.0.1:$port/ctl/avt",
        avTransportType = SsdpDiscovery.AV_TRANSPORT_1,
    )

    @Test fun descriptionAtExactLimitAcceptedAndOverLimitRejected() {
        val exact = padXmlTo(FakeRenderer.DESCRIPTION, MAX_DEVICE_RESPONSE_BYTES)
        val over = padXmlTo(FakeRenderer.DESCRIPTION, MAX_DEVICE_RESPONSE_BYTES + 1024)
        withServer({ server ->
            server.createContext("/exact.xml") { ex ->
                ex.sendResponseHeaders(200, exact.size.toLong())
                ex.responseBody.use { it.write(exact) }
            }
            server.createContext("/over-fixed.xml") { ex ->
                ex.sendResponseHeaders(200, over.size.toLong())
                ex.responseBody.use { it.write(over) }
            }
            server.createContext("/over-chunked.xml") { ex ->
                ex.sendResponseHeaders(200, 0)
                ex.responseBody.use { it.write(over) }
            }
            server.createContext("/endless.xml") { ex ->
                ex.sendResponseHeaders(200, 0)
                val chunk = ByteArray(16 * 1024) { 'a'.code.toByte() }
                runCatching {
                    ex.responseBody.use { out ->
                        while (true) {
                            out.write(chunk)
                            out.flush()
                        }
                    }
                }
            }
        }) { port ->
            assertNotNull(DeviceDescription.fetch("http://127.0.0.1:$port/exact.xml"), "256 KB description must be accepted")
            assertNull(DeviceDescription.fetch("http://127.0.0.1:$port/over-fixed.xml"), "257 KB description (fixed length) must be rejected")
            assertNull(DeviceDescription.fetch("http://127.0.0.1:$port/over-chunked.xml"), "257 KB description (chunked) must be rejected")

            val start = System.nanoTime()
            assertNull(DeviceDescription.fetch("http://127.0.0.1:$port/endless.xml", timeoutMs = 2000), "endless description must be rejected")
            val elapsedMs = (System.nanoTime() - start) / 1_000_000
            assertTrue(elapsedMs < 1800, "endless description should stop immediately after 256 KB, took ${elapsedMs}ms")
        }
    }

    @Test fun controlResponseAtExactLimitAcceptedAndOverLimitRejectedWithoutRetry() {
        val soapOk = "<?xml version=\"1.0\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\">" +
            "<s:Body><u:GetTransportInfoResponse xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\">" +
            "<CurrentTransportState>PLAYING</CurrentTransportState></u:GetTransportInfoResponse></s:Body></s:Envelope>"
        val exact = padXmlTo(soapOk, MAX_DEVICE_RESPONSE_BYTES)
        val over = padXmlTo(soapOk, MAX_DEVICE_RESPONSE_BYTES + 1024)
        val hits = AtomicInteger(0)

        withServer({ server ->
            server.createContext("/ctl/exact") { ex ->
                ex.requestBody.readBytes()
                ex.sendResponseHeaders(200, exact.size.toLong())
                ex.responseBody.use { it.write(exact) }
            }
            server.createContext("/ctl/over-fixed") { ex ->
                hits.incrementAndGet()
                ex.requestBody.readBytes()
                ex.sendResponseHeaders(200, over.size.toLong())
                ex.responseBody.use { it.write(over) }
            }
            server.createContext("/ctl/over-chunked") { ex ->
                ex.requestBody.readBytes()
                ex.sendResponseHeaders(200, 0)
                ex.responseBody.use { it.write(over) }
            }
            server.createContext("/ctl/error-over") { ex ->
                ex.requestBody.readBytes()
                ex.sendResponseHeaders(500, 0)
                ex.responseBody.use { it.write(over) }
            }
            server.createContext("/ctl/endless") { ex ->
                ex.requestBody.readBytes()
                ex.sendResponseHeaders(200, 0)
                val chunk = ByteArray(16 * 1024) { 'b'.code.toByte() }
                runCatching {
                    ex.responseBody.use { out ->
                        while (true) {
                            out.write(chunk)
                            out.flush()
                        }
                    }
                }
            }
        }) { port ->
            val exactTv = rendererAt(port).copy(avTransportUrl = "http://127.0.0.1:$port/ctl/exact")
            assertEquals("PLAYING", AvTransport(exactTv).state(), "256 KB control answer must be accepted")

            val overFixedTv = rendererAt(port).copy(avTransportUrl = "http://127.0.0.1:$port/ctl/over-fixed")
            assertFailsWith<IOException> { AvTransport(overFixedTv).state() }
            assertEquals(1, hits.get(), "oversized SOAP answer must not be retried")

            val overChunkedTv = rendererAt(port).copy(avTransportUrl = "http://127.0.0.1:$port/ctl/over-chunked")
            assertFailsWith<IOException> { AvTransport(overChunkedTv).state() }

            val overErrorTv = rendererAt(port).copy(avTransportUrl = "http://127.0.0.1:$port/ctl/error-over")
            assertFailsWith<IOException> { AvTransport(overErrorTv).state() }

            val endlessTv = rendererAt(port).copy(avTransportUrl = "http://127.0.0.1:$port/ctl/endless", )
            val start = System.nanoTime()
            assertFailsWith<IOException> { AvTransport(endlessTv, timeoutMs = 2000).state() }
            val elapsedMs = (System.nanoTime() - start) / 1_000_000
            assertTrue(elapsedMs < 1800, "endless control response should stop immediately after 256 KB, took ${elapsedMs}ms")
        }
    }

    @Test fun ssdpLocationMustMatchExactSenderIp() {
        val v4 = InetAddress.getByName("192.168.1.20")
        assertTrue(SsdpResponse.locationMatchesSender("http://192.168.1.20:8080/desc.xml", v4))
        assertTrue(SsdpResponse.locationMatchesSender("http://192.168.1.20/desc.xml", v4))
        assertFalse(SsdpResponse.locationMatchesSender("http://192.168.1.99:8080/desc.xml", v4))
        assertFalse(SsdpResponse.locationMatchesSender("http://localhost:8080/desc.xml", v4))
        assertFalse(SsdpResponse.locationMatchesSender("http://tv.local:8080/desc.xml", v4))
        assertFalse(SsdpResponse.locationMatchesSender("http://192.168.1.20@192.168.1.99:8080/desc.xml", v4))
        assertFalse(SsdpResponse.locationMatchesSender("https://192.168.1.20:8080/desc.xml", v4))
        assertFalse(SsdpResponse.locationMatchesSender("file:///etc/passwd", v4))
        assertFalse(SsdpResponse.locationMatchesSender("http://192.168.1.20:8080/desc.xml", loopback))

        val v6 = InetAddress.getByName("::1")
        assertTrue(SsdpResponse.locationMatchesSender("http://[0:0:0:0:0:0:0:1]:8080/desc.xml", v6))
        assertFalse(SsdpResponse.locationMatchesSender("http://127.0.0.1:8080/desc.xml", v6))
    }

    @Test fun ssdpDiscoveryIgnoresDescriptionPointingToDifferentHost() {
        val otherHostHits = AtomicInteger(0)
        withServer({ server ->
            server.createContext("/desc.xml") { ex ->
                otherHostHits.incrementAndGet()
                val body = FakeRenderer.DESCRIPTION.toByteArray()
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
        }) { port ->
            // Both point to another host than 127.0.0.1 (different IP and hostname).
            val spoofed = listOf(
                "uuid:other-ip" to "http://192.0.2.1:$port/desc.xml",
                "uuid:hostname" to "http://localhost:$port/desc.xml",
            )
            FakeSsdpResponder(spoofed).use { ssdp ->
                val finder = RendererFinder(SsdpDiscovery(target = ssdp.address, interfaceAddresses = { listOf(loopback) }))
                val found = mutableListOf<Renderer>()
                finder.find(timeoutMs = 500) { found += it }
                assertTrue(found.isEmpty(), "SSDP replies with mismatched LOCATION host must be ignored")
                assertEquals(0, otherHostHits.get(), "mismatched LOCATION URL must never be fetched")
            }
        }
    }

    @Test fun manuallyTypedAddressWithHostnameRemainsAllowed() {
        FakeRenderer().use { tv ->
            val port = tv.location.substringAfter("127.0.0.1:").substringBefore("/desc.xml").toInt()
            val byIp = DeviceDescription.fetch(tv.location)
            assertNotNull(byIp, "manually entered IP address must stay allowed")
            val byHostname = DeviceDescription.fetch("http://localhost:$port/desc.xml")
            assertNotNull(byHostname, "manually entered hostname address must stay allowed")
        }
    }

    @Test fun descriptionRedirectToAnotherHostIsRefused() {
        val targetHits = AtomicInteger(0)
        withServer({ target ->
            target.createContext("/desc.xml") { ex ->
                targetHits.incrementAndGet()
                val body = FakeRenderer.DESCRIPTION.toByteArray()
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
        }) { targetPort ->
            withServer({ redirector ->
                redirector.createContext("/desc.xml") { ex ->
                    ex.responseHeaders.add("Location", "http://127.0.0.1:$targetPort/desc.xml")
                    ex.sendResponseHeaders(302, -1)
                    ex.close()
                }
            }) { redirectPort ->
                assertNull(
                    DeviceDescription.fetch("http://127.0.0.1:$redirectPort/desc.xml"),
                    "302 redirect from device description must be refused",
                )
                assertEquals(0, targetHits.get(), "redirect target server must receive 0 requests")
            }
        }
    }
}
