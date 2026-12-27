package com.ks.beam.tv

import android.content.Context
import android.content.pm.ApplicationInfo
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.ks.beam.android.AndroidSecretBox
import com.ks.beam.core.live.DevOnlyCodePairing
import com.ks.beam.core.live.FrameQueue
import com.ks.beam.core.live.H264
import com.ks.beam.core.live.KsSyncPairer
import com.ks.beam.core.live.LiveFormat
import com.ks.beam.core.live.LiveFrame
import com.ks.beam.core.live.LivePairingStore
import com.ks.beam.core.live.LiveShow
import com.ks.beam.core.live.LiveSyncNative
import com.ks.beam.core.live.PairedDevice
import com.ks.beam.core.live.PairedLivePairing
import com.ks.beam.core.live.PairedPeer
import com.ks.beam.core.live.QuickReceiver
import com.ks.beam.core.live.ShowEnd
import com.ks.utility.sync.KsSyncNative
import com.ks.utility.sync.PairingGuard
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The screen being shown: who sends it, its size, and whether the connection is lost just now. */
data class LiveNow(val name: String, val width: Int, val height: Int, val lost: Boolean = false)

/**
 * Shows a live screen (specs/live.md, section 4): [QuickReceiver] takes the frames, MediaCodec decodes
 * them straight onto a [SurfaceHolder]'s surface. Each picture goes to the display as soon as it is
 * decoded; nothing is kept to smooth the movement. Pairing uses `ks-sync` (J-PAKE) once per device
 * with [PairingGuard] (2 minutes, 3 tries) and stores only `tokenHash` under the Android Keystore.
 * [now], [code] (active one-time PIN), and [pairedDevices] are read on the main thread.
 */
class LiveView private constructor(
    private val deviceName: String,
    private val store: LivePairingStore,
    private val onStart: () -> Unit,
) : LiveShow, AutoCloseable {
    var now by mutableStateOf<LiveNow?>(null)
        private set

    /** The active one-time 6-digit pairing PIN while [PairingGuard.isShown] is true; null otherwise. */
    var code by mutableStateOf<String?>(null)
        private set

    /** Devices paired with this TV (names and IDs only; no secret). */
    var pairedDevices by mutableStateOf(store.peers())
        private set

    /** Port currently accepting J-PAKE pairing; null when no PIN is shown. */
    @Volatile var pairPort: Int? = null
        private set

    private val main = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("ks-beam-live-decode").apply { start() }
    private val work = Handler(thread.looper)
    private val guard = PairingGuard()
    private val pairLock = Any()
    @Volatile private var pairingActive = false
    @Volatile private var pairingThread: Thread? = null
    private val hidePin = Runnable { stopPairing() }

    // Only on [work].
    private var display: Surface? = null
    private var format: LiveFormat? = null
    private var codec: MediaCodec? = null
    private val inputs = ArrayDeque<Int>()
    private val waiting = FrameQueue(maxFrames = 3, maxAgeMs = 100)
    private var failures = 0
    private var asking = false
    private var lastTimeUs = 0L
    private val received = object : LinkedHashMap<Long, Long>() {
        override fun removeEldestEntry(eldest: Map.Entry<Long, Long>) = size > 120
    }
    private val times = mutableListOf<Double>()
    private val decodeTimes = mutableListOf<Double>()
    private var decoded = 0

    val port: Int get() = quick.port

    /** Opens a fresh 2-minute, 3-try pairing window on a new J-PAKE port. */
    fun showPin() {
        stopPairing()
        if (!LiveSyncNative.ensureLoaded()) {
            Log.w(TAG, "libks_sync unavailable; cannot show pairing PIN")
            return
        }
        val pin = try {
            KsSyncNative.newPin().toString(StandardCharsets.US_ASCII)
        } catch (e: Exception) {
            Log.w(TAG, "could not generate pairing PIN", e)
            return
        }
        val ownKey = try {
            store.ownPkcs8()
        } catch (e: Exception) {
            Log.w(TAG, "could not load device key", e)
            return
        }
        val listener = try {
            KsSyncNative.bindListener("0.0.0.0", 0)
        } catch (e: Exception) {
            ownKey.fill(0)
            Log.w(TAG, "could not bind pairing port", e)
            return
        }
        val listeningPort = listener.port
        synchronized(pairLock) {
            guard.show()
            pairingActive = true
            pairPort = listeningPort
        }
        main.post {
            code = pin
            main.removeCallbacks(hidePin)
            main.postDelayed(hidePin, PairingGuard.SHOWN_MS)
        }
        val safeName = KsSyncPairer.sanitizeDeviceName(deviceName)
        val worker = Thread({
            val pinBytes = pin.toByteArray(StandardCharsets.US_ASCII)
            try {
                while (pairingActive && synchronized(pairLock) { guard.isShown }) {
                    val began = synchronized(pairLock) { guard.begin() }
                    if (!began) break
                    var paired = false
                    try {
                        val res = KsSyncNative.pairListen(listener, ownKey, safeName, pinBytes, 15_000)
                        if (!pairingActive) {
                            synchronized(pairLock) { guard.end(false) }
                            break
                        }
                        val spent = synchronized(pairLock) { guard.spend() }
                        if (spent) {
                            val id = LivePairingStore.hex(res.peerKey)
                            store.put(PairedDevice(id = id, name = res.peerName, peerKey = res.peerKey, secret = res.tokenHash))
                            paired = true
                            main.post { pairedDevices = store.peers() }
                            Log.i(TAG, "paired device: ${res.peerName}")
                        }
                    } catch (e: Exception) {
                        if (!pairingActive) {
                            synchronized(pairLock) { guard.end(false) }
                            break
                        }
                        synchronized(pairLock) { guard.spend() }
                        Log.w(TAG, "pairing attempt failed: ${e.message}")
                    } finally {
                        if (pairingActive) synchronized(pairLock) { guard.end(paired) }
                    }
                    if (paired || !synchronized(pairLock) { guard.isShown }) break
                }
            } finally {
                ownKey.fill(0)
                pinBytes.fill(0)
                // Always close the listener on the pairing thread itself (never while accept() runs elsewhere).
                runCatching { listener.close() }
                synchronized(pairLock) {
                    if (pairPort == listeningPort) {
                        pairingActive = false
                        pairPort = null
                        guard.hide()
                    }
                }
                main.post {
                    if (code == pin) {
                        code = null
                        main.removeCallbacks(hidePin)
                    }
                }
            }
        }, "ks-beam-live-pair").apply { isDaemon = true }
        pairingThread = worker
        worker.start()
    }

    /** Closes the active pairing window safely by waking accept() via loopback. */
    fun stopPairing() {
        val portToWake: Int?
        synchronized(pairLock) {
            pairingActive = false
            portToWake = pairPort
            pairPort = null
            guard.hide()
        }
        main.post {
            main.removeCallbacks(hidePin)
            code = null
        }
        if (portToWake != null) {
            Thread({
                runCatching { Socket().use { it.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), portToWake), 300) } }
            }, "ks-beam-pair-wake").apply { isDaemon = true }.start()
        }
        pairingThread?.let { t ->
            if (Thread.currentThread() !== t) runCatching { t.join(500) }
        }
        pairingThread = null
    }

    /** Removes a paired device, ends any active live session, and opens a fresh PIN if none remain. */
    fun forgetDevice(id: String) {
        if (!store.forget(id)) return
        quick.stop()
        val remaining = store.peers()
        main.post { pairedDevices = remaining }
        if (remaining.isEmpty()) showPin()
    }

    /** Ends the live screen, if there is one, and tells its sender. */
    fun stop() = quick.stop()

    /** Ends the live screen and waits briefly until MediaCodec is released, before ExoPlayer opens one. */
    fun stopAndRelease(timeoutMs: Long = 1000L) {
        quick.stop()
        main.removeCallbacks(notSeen)
        if (Looper.myLooper() == Looper.getMainLooper()) now = null else main.post { now = null }
        val done = CountDownLatch(1)
        if (work.post { release(); format = null; done.countDown() }) {
            done.await(timeoutMs, TimeUnit.MILLISECONDS)
        }
    }

    override fun close() {
        stopPairing()
        quick.close()
        work.post { release(); thread.quitSafely() }
    }

    // ---- From the network -------------------------------------------------------------------------

    override fun started(name: String) {
        work.post { failures = 0; lastTimeUs = 0; times.clear(); waiting.restart() }
        main.post {
            now = LiveNow(name, 16, 9)
            onStart()
            // Kiran Beam could not come forward (another app is on screen and Android forbids it).
            main.postDelayed(notSeen, NOT_SEEN_MS)
        }
    }

    override fun format(f: LiveFormat) {
        main.post { now = now?.copy(width = f.width, height = f.height) }
        work.post {
            waiting.restart()
            // The same again after a lost connection: the decoder and its last picture stay.
            val same = format?.let { it.width == f.width && it.height == f.height && it.sps.contentEquals(f.sps) && it.pps.contentEquals(f.pps) }
            if (same != true) { release(); format = f }
            open()
        }
    }

    override fun frame(annexB: ByteArray, ptsUs: Long, key: Boolean, receivedNs: Long) {
        work.post {
            val waited = waiting.waitingForKey
            waiting.offer(LiveFrame(annexB, ptsUs, key, receivedNs))
            feed()
            if (!waited && waiting.waitingForKey) askForKey()
        }
    }

    override fun lost() { main.post { now = now?.copy(lost = true) } }

    override fun back() {
        work.post { waiting.restart() }
        main.post { now = now?.copy(lost = false) }
    }

    override fun ended(reason: ShowEnd) {
        Log.i(TAG, "live ended: $reason")
        work.post { release(); format = null; summary() }
        main.post { main.removeCallbacks(notSeen); now = null }
    }

    // ---- The surface ------------------------------------------------------------------------------

    private val notSeen = Runnable { if (!seen) stop() }
    private var seen = false

    val surface = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) {
            seen = true
            val s = holder.surface
            work.post { display = s; open() }
        }
        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
        override fun surfaceDestroyed(holder: SurfaceHolder) {
            seen = false
            // The surface is gone when this returns, so the decoder must have let go of it.
            val done = CountDownLatch(1)
            if (work.post { display = null; release(); done.countDown() }) {
                done.await(1, TimeUnit.SECONDS)
            }
        }
    }

    // ---- Decoding, on [work] ----------------------------------------------------------------------

    private fun open() {
        val f = format ?: return
        val to = display ?: return
        if (codec != null) return
        val c = try {
            MediaCodec.createDecoderByType(MIME)
        } catch (e: Exception) {
            return failed("no decoder", e)
        }
        codec = c
        try {
            val settings = MediaFormat.createVideoFormat(MIME, f.width, f.height).apply {
                setByteBuffer("csd-0", ByteBuffer.wrap(H264.withStart(f.sps)))
                setByteBuffer("csd-1", ByteBuffer.wrap(H264.withStart(f.pps)))
                setInteger(MediaFormat.KEY_PRIORITY, 0) // real time
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, (f.width * f.height * 3 / 2).coerceIn(512 * 1024, 4 * 1024 * 1024))
                // Asked for only where the decoder has it: others may refuse the whole format.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                    c.codecInfo.getCapabilitiesForType(MIME).isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
                ) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            c.setCallback(callback, work)
            c.configure(settings, to, null, 0)
            c.setOnFrameRenderedListener({ from, timeUs, shownNs -> if (from === codec) shown(timeUs, shownNs) }, work)
            c.start()
            Log.i(TAG, "live ${f.width}x${f.height} on ${c.name}, low latency ${settings.containsKey(MediaFormat.KEY_LOW_LATENCY)}")
        } catch (e: Exception) {
            return failed("decoder did not start", e)
        }
        askForKey()
    }

    private val callback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(from: MediaCodec, index: Int) {
            if (from !== codec) return
            inputs.addLast(index)
            feed()
        }
        override fun onOutputBufferAvailable(from: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            if (from !== codec) return
            received[info.presentationTimeUs]?.let { decodeTimes += (System.nanoTime() - it) / 1e6 }
            decoded++
            // "Now": of two pictures that are ready for the same refresh only the newer is shown.
            try { from.releaseOutputBuffer(index, System.nanoTime()) } catch (e: IllegalStateException) { failed("decoder", e) }
        }
        override fun onOutputFormatChanged(from: MediaCodec, format: MediaFormat) {}
        override fun onError(from: MediaCodec, e: MediaCodec.CodecException) { if (from === codec) failed("decoder", e) }
    }

    private fun feed() {
        val c = codec ?: return
        while (inputs.isNotEmpty()) {
            val frame = waiting.poll(System.nanoTime()) ?: break
            val index = inputs.removeFirst()
            try {
                val buffer = c.getInputBuffer(index) ?: return failed("no input buffer", null)
                if (buffer.capacity() < frame.data.size) return failed("a frame of ${frame.data.size} bytes does not fit", null)
                buffer.clear()
                buffer.put(frame.data)
                lastTimeUs = maxOf(frame.ptsUs, lastTimeUs + 1) // each picture has its own time
                received[lastTimeUs] = frame.atNs
                c.queueInputBuffer(index, 0, frame.data.size, lastTimeUs, if (frame.key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
            } catch (e: IllegalStateException) {
                return failed("decoder", e)
            }
        }
        if (waiting.waitingForKey) askForKey()
    }

    /** Asks for a keyframe until one is here. */
    private fun askForKey() {
        if (asking) return
        asking = true
        quick.requestKeyframe()
        work.postDelayed(askAgain, ASK_KEY_EVERY_MS)
    }
    private val askAgain: Runnable = Runnable { asking = false; if (codec != null && waiting.waitingForKey) askForKey() }

    /** A new decoder, a few times; then the live screen ends. */
    private fun failed(what: String, e: Exception?) {
        Log.w(TAG, "live: $what", e)
        release()
        waiting.restart()
        if (++failures > MAX_FAILURES) quick.stop() else open()
    }

    private fun release() {
        val c = codec ?: return
        codec = null
        inputs.clear()
        received.clear()
        runCatching { c.stop() }
        c.release()
    }

    // ---- Times: numbers only ----------------------------------------------------------------------

    private fun shown(timeUs: Long, shownNs: Long) {
        val ms = (shownNs - (received.remove(timeUs) ?: return)) / 1e6
        Log.d(TAG, "live shown %.1f".format(java.util.Locale.ROOT, ms))
        times += ms
        if (times.size >= 300) summary()
    }

    private fun summary() {
        if (times.isEmpty()) return
        val s = times.sorted()
        val d = decodeTimes.sorted()
        Log.i(
            TAG, "live times ms: shown n=%d median=%.1f p95=%.1f max=%.1f; decoded n=%d median=%.1f; dropped=%d"
                .format(java.util.Locale.ROOT, s.size, s[s.size / 2], s[s.size * 95 / 100], s.last(), decoded, d.getOrElse(d.size / 2) { 0.0 }, waiting.dropped),
        )
        times.clear()
        decodeTimes.clear()
        decoded = 0
    }

    // Last, so everything above is there when the first sender connects.
    private val quick = QuickReceiver.forPairings(
        pairings = { store.all().map { PairedLivePairing(it.secret) } },
        show = this,
    )

    init {
        if (pairedDevices.isEmpty()) showPin()
    }

    companion object {
        private const val TAG = "KSBeam"
        private const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC
        private const val ASK_KEY_EVERY_MS = 500L
        private const val MAX_FAILURES = 3
        private const val NOT_SEEN_MS = 10_000L

        /**
         * Creates the live receiver backed by `ks-sync` J-PAKE pairing and Android Keystore storage.
         * Release enablement moves in Commit 3; DEV-only guard stays here for Commit 2.
         */
        fun create(context: Context, onStart: () -> Unit): LiveView? {
            val debuggable = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
            if (!debuggable || !DevOnlyCodePairing.allowed) return null
            if (!LiveSyncNative.ensureLoaded()) {
                Log.w(TAG, "libks_sync not loaded; live receiver disabled")
                return null
            }
            return try {
                val store = AndroidSecretBox.openStore(context)
                LiveView(tvName(context), store, onStart)
            } catch (e: java.io.IOException) {
                Log.w(TAG, "live receiver did not start", e)
                null
            }
        }
    }
}
