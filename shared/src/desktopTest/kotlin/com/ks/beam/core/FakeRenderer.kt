package com.ks.beam.core

import com.sun.net.httpserver.HttpServer
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A DLNA renderer for tests: serves a device description and records the SOAP actions it gets.
 * [faultFor] makes an action answer with a UPnP error code.
 */
class FakeRenderer(
    private val faultFor: Map<String, Int> = emptyMap(),
    private val id: String = "uuid:1234-abcd",
    /** How long the TV takes to answer each control action, and to hand out its description. */
    private val actionDelayMs: Long = 0,
    private val descriptionDelayMs: Long = 0,
    /** Reports "stopped" but pauses again 150 ms later, once per file, as Whale OS projectors do at times. */
    private val pausesOnStop: Boolean = false,
    /** On Play, fails asynchronously with STOPPED + CurrentTransportStatus=ERROR_OCCURRED at 0:00:00. */
    private val asyncError: Boolean = false,
    /** On Play, fetches CurrentURI over HTTP (setting MediaServer.asked), then stays STOPPED at 0:00:00 with status OK. */
    private val fetchAndStop: Boolean = false,
    private val trackDuration: String = "0:01:40",
) : AutoCloseable {
    val actions = CopyOnWriteArrayList<Pair<String, String>>() // action to request body
    private val http = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    val location: String get() = "http://127.0.0.1:${http.address.port}/desc.xml"

    init {
        http.createContext("/desc.xml") { ex ->
            Thread.sleep(descriptionDelayMs)
            val body = DESCRIPTION.replace("uuid:1234-abcd", id).toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        http.createContext("/ctl/avt") { ex ->
            val soapAction = ex.requestHeaders.getFirst("SOAPACTION").orEmpty().trim('"')
            val action = soapAction.substringAfter('#')
            val requestBody = ex.requestBody.readBytes().decodeToString()
            actions += action to requestBody
            Thread.sleep(actionDelayMs)
            val code = faultFor[action]
            if (code == null) when (action) {
                "SetAVTransportURI" -> {
                    Regex("<CurrentURI>(.*?)</CurrentURI>").find(requestBody)?.let { currentUri = it.groupValues[1] }
                }
                "Play" -> {
                    if (asyncError) {
                        lastState = "STOPPED"
                        transportStatus = "ERROR_OCCURRED"
                        relTime = "0:00:00"
                        slipsBackAt = 0
                    } else if (fetchAndStop) {
                        currentUri?.let { uri -> runCatching { URL(uri).openStream().use { it.readBytes() } } }
                        transportStatus = "OK"
                        lastState = "STOPPED"
                        relTime = "0:00:00"
                        slipsBackAt = 0
                    } else {
                        lastState = "PLAYING"
                        transportStatus = "OK"
                        slipsBackAt = 0
                    }
                }
                "Pause" -> lastState = "PAUSED_PLAYBACK"
                "Stop" -> {
                    slipsBackAt = if (pausesOnStop && lastState == "PLAYING") System.currentTimeMillis() + 150 else 0
                    lastState = "STOPPED"
                    transportStatus = "OK"
                }
            }
            val (status, body) = if (code != null) {
                500 to envelope("<s:Fault><faultcode>s:Client</faultcode><faultstring>UPnPError</faultstring><detail>" +
                    "<UPnPError xmlns=\"urn:schemas-upnp-org:control-1-0\"><errorCode>$code</errorCode>" +
                    "<errorDescription>Illegal MIME-type</errorDescription></UPnPError></detail></s:Fault>")
            } else {
                200 to envelope("<u:${action}Response xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\">" +
                    responseArgs(action) + "</u:${action}Response>")
            }
            val bytes = body.toByteArray()
            ex.sendResponseHeaders(status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        http.createContext("/ctl/rc") { ex ->
            val action = ex.requestHeaders.getFirst("SOAPACTION").orEmpty().trim('"').substringAfter('#')
            val request = ex.requestBody.readBytes().decodeToString()
            actions += action to request
            if (action == "SetVolume") {
                Regex("<DesiredVolume>(\\d+)</DesiredVolume>").find(request)?.let { volume = it.groupValues[1].toInt() }
            }
            val args = if (action == "GetVolume") "<CurrentVolume>$volume</CurrentVolume>" else ""
            val bytes = envelope("<u:${action}Response xmlns:u=\"urn:schemas-upnp-org:service:RenderingControl:1\">$args</u:${action}Response>").toByteArray()
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        http.start()
    }

    @Volatile private var lastState = "PLAYING"
    @Volatile var transportStatus = "OK"
    @Volatile private var currentUri: String? = null

    /** Where in the 0:01:40 file the TV is. */
    @Volatile var relTime = "0:00:42"

    /** The file has played to its end: the TV reports [state] there. */
    fun finish(state: String) { relTime = "0:01:40"; lastState = state }

    /** Plays on, but reports STOPPED, as some Google TVs do for a song. */
    fun playWhileReportingStopped() { startedAt = System.currentTimeMillis(); lastState = "STOPPED" }
    @Volatile private var startedAt = 0L
    private fun reportedTime() = if (startedAt == 0L) relTime
        else "0:00:%02d".format(((System.currentTimeMillis() - startedAt) / 1000).coerceAtMost(59))

    @Volatile private var slipsBackAt = 0L
    val transportState: String
        get() = if (slipsBackAt in 1..System.currentTimeMillis()) "PAUSED_PLAYBACK" else lastState

    /** The TV's volume as RenderingControl reports and sets it. */
    @Volatile var volume = 30

    private fun responseArgs(action: String) = when (action) {
        "GetPositionInfo" -> "<Track>1</Track><TrackDuration>$trackDuration</TrackDuration><RelTime>${reportedTime()}</RelTime>"
        "GetTransportInfo" -> "<CurrentTransportState>$transportState</CurrentTransportState><CurrentTransportStatus>$transportStatus</CurrentTransportStatus>"
        else -> ""
    }

    private fun envelope(inner: String) =
        "<?xml version=\"1.0\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body>$inner</s:Body></s:Envelope>"

    override fun close() = http.stop(0)

    companion object {
        val DESCRIPTION = """
            <?xml version="1.0"?>
            <root xmlns="urn:schemas-upnp-org:device-1-0">
              <specVersion><major>1</major><minor>0</minor></specVersion>
              <device>
                <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>
                <friendlyName>Living Room TV</friendlyName>
                <manufacturer>Test Co</manufacturer>
                <modelName>TV-55</modelName>
                <UDN>uuid:1234-abcd</UDN>
                <serviceList>
                  <service>
                    <serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType>
                    <controlURL>/ctl/rc</controlURL>
                  </service>
                  <service>
                    <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
                    <controlURL>/ctl/avt</controlURL>
                  </service>
                </serviceList>
              </device>
            </root>
        """.trimIndent()
    }
}

/** Answers an SSDP M-SEARCH with one reply for each of [devices] (USN device part to description address); records the request. */
class FakeSsdpResponder(private val devices: List<Pair<String, String>>) : AutoCloseable {
    constructor(location: String) : this(listOf("uuid:1234-abcd" to location))

    private val socket = DatagramSocket(InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
    val address: InetSocketAddress get() = InetSocketAddress(InetAddress.getLoopbackAddress(), socket.localPort)
    @Volatile var lastRequest: String = ""

    private val thread = Thread {
        val buf = ByteArray(2048)
        while (!socket.isClosed) {
            val p = DatagramPacket(buf, buf.size)
            runCatching { socket.receive(p) }.onFailure { return@Thread }
            lastRequest = String(p.data, 0, p.length)
            for ((id, location) in devices) {
                val reply = ("HTTP/1.1 200 OK\r\nCACHE-CONTROL: max-age=1800\r\nEXT:\r\nLOCATION: $location\r\n" +
                    "ST: urn:schemas-upnp-org:service:AVTransport:1\r\n" +
                    "USN: $id::urn:schemas-upnp-org:service:AVTransport:1\r\n\r\n").toByteArray()
                runCatching { socket.send(DatagramPacket(reply, reply.size, p.socketAddress)) }
            }
        }
    }.apply { isDaemon = true; start() }

    override fun close() = socket.close()
}
