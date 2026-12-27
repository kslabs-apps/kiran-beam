package com.ks.beam.core

import com.ks.beam.core.live.LiveWire
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import javax.xml.parsers.DocumentBuilderFactory

/** A DLNA media renderer: a TV, projector or speaker that can play an address it is given. */
data class Renderer(
    val id: String,
    val name: String,
    val manufacturer: String,
    val model: String,
    /** Absolute control URL of the AVTransport service. */
    val avTransportUrl: String,
    /** The exact AVTransport service type the device declared (`…:AVTransport:1` or `:2`). */
    val avTransportType: String,
    /** Absolute control URL of the RenderingControl service (the TV's volume); null when it has none. */
    val renderingControlUrl: String? = null,
    val renderingControlType: String? = null,
    /** The address of its device description, to find it again without a search; empty when unknown. */
    val location: String = "",
    /** ConnectionManager: which formats the device says it plays. */
    val connectionManagerUrl: String? = null,
    val connectionManagerType: String? = null,
    /** Where Kiran Beam on the TV takes a live screen (specs/live.md); null for every other device. */
    val livePort: Int? = null,
    /** Where Kiran Beam on the TV accepts one-time J-PAKE pairing (ks-sync); null when not pairing now. */
    val pairPort: Int? = null,
) {
    /** The renderer's host, used to pick the local interface that reaches it. */
    val host: String get() = URI(avTransportUrl).host
}

object DeviceDescription {
    /**
     * Parses a UPnP device description fetched from [location]. Returns null when the device has
     * no AVTransport service (specs/casting.md, section 1).
     */
    fun parse(xml: ByteArray, location: String): Renderer? {
        val doc = safeXml().newDocumentBuilder().parse(ByteArrayInputStream(xml))
        val root = doc.documentElement
        val base = root.firstText("URLBase")?.takeIf { it.isNotBlank() } ?: location
        val device = root.getElementsByTagNameNS("*", "device").item(0) as? Element ?: return null

        var avt: Pair<String, String>? = null // control URL to service type
        var rc: Pair<String, String>? = null
        var cm: Pair<String, String>? = null
        val services = root.getElementsByTagNameNS("*", "service")
        for (i in 0 until services.length) {
            val service = services.item(i) as Element
            val type = service.firstText("serviceType").orEmpty()
            val control = service.firstText("controlURL") ?: continue
            val url = URL(URL(base), control).toString()
            when {
                type.contains(":service:AVTransport:") && avt == null -> avt = url to type
                type.contains(":service:RenderingControl:") && rc == null -> rc = url to type
                type.contains(":service:ConnectionManager:") && cm == null -> cm = url to type
            }
        }
        if (avt != null) {
            return Renderer(
                id = device.firstText("UDN").orEmpty().ifEmpty { location },
                name = device.firstText("friendlyName").orEmpty().ifEmpty { URI(location).host },
                manufacturer = device.firstText("manufacturer").orEmpty(),
                model = device.firstText("modelName").orEmpty(),
                avTransportUrl = avt.first,
                avTransportType = avt.second,
                renderingControlUrl = rc?.first,
                renderingControlType = rc?.second,
                location = location,
                connectionManagerUrl = cm?.first,
                connectionManagerType = cm?.second,
                livePort = livePort(device),
                pairPort = pairPort(device),
            )
        }
        return null
    }

    /** The port our own TV app announces, when it speaks a version of the live connection we know. */
    private fun livePort(device: Element): Int? {
        val e = device.getElementsByTagNameNS(LIVE_NAMESPACE, LIVE_ELEMENT).item(0) as? Element ?: return null
        if (e.getAttribute("version") != LiveWire.VERSION.toString()) return null
        return e.textContent.trim().toIntOrNull()?.takeIf { it in 1..65535 }
    }

    /** The pairing port announced alongside the live port while the TV accepts a new device. */
    private fun pairPort(device: Element): Int? {
        val e = device.getElementsByTagNameNS(LIVE_NAMESPACE, LIVE_ELEMENT).item(0) as? Element ?: return null
        if (e.getAttribute("version") != LiveWire.VERSION.toString()) return null
        return e.getAttribute("pair").trim().toIntOrNull()?.takeIf { it in 1..65535 }
    }

    const val LIVE_NAMESPACE = "urn:kslabs-apps:beam-live"
    const val LIVE_ELEMENT = "X_KSLIVE"

    /** Fetches and parses the description at [location]; null on any failure. */
    fun fetch(location: String, timeoutMs: Int = 3000): Renderer? = runCatching {
        val c = URL(location).openConnection() as HttpURLConnection
        c.instanceFollowRedirects = false
        c.connectTimeout = timeoutMs
        c.readTimeout = timeoutMs
        try {
            if (c.responseCode != 200) return null
            if (c.contentLengthLong > MAX_DEVICE_RESPONSE_BYTES) return null
            parse(c.inputStream.use { it.readAtMost() }, location)
        } finally {
            c.disconnect()
        }
    }.getOrNull()
}

/** The first descendant element named [name] (any namespace), its trimmed text. */
internal fun Element.firstText(name: String): String? =
    (getElementsByTagNameNS("*", name).item(0) as? Element)?.textContent?.trim()

/** A namespace-aware parser that refuses DOCTYPEs and never expands entities. */
internal fun safeXml(): DocumentBuilderFactory = DocumentBuilderFactory.newInstance().apply {
    isNamespaceAware = true
    isExpandEntityReferences = false
    // Not every platform's parser knows every feature (Android's does not); each is best effort.
    runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
    runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
    runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
}
