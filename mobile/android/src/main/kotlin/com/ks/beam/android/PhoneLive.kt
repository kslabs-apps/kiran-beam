package com.ks.beam.android

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Surface
import com.ks.beam.core.live.LiveArea
import com.ks.beam.core.live.LiveCapture
import com.ks.beam.core.live.LiveEnd
import com.ks.beam.core.live.LiveFormat
import com.ks.beam.core.live.LiveSink
import com.ks.beam.core.live.LiveWhat
import com.ks.beam.core.live.LiveWindow
import com.ks.beam.core.live.ScreenSource
import com.ks.beam.ui.LiveChoice
import com.ks.beam.ui.LiveOutline
import com.ks.beam.ui.LiveScreens
import com.ks.beam.ui.LiveSize
import kotlinx.coroutines.CompletableDeferred

/**
 * "Show on the TV" on a phone (specs/live.md, section 5). Android asks each time what may be read, one
 * app or the entire screen, and gives a [MediaProjection] for that one showing. Only the main thread
 * calls this, except [source].
 */
internal class PhoneLiveScreens(private val activity: MainActivity) : LiveScreens {
    private val app: Context = activity.applicationContext

    override val choices = listOf(LiveChoice.Whole)
    override fun labels(title: String, stop: String) { LiveService.words = title to stop }

    override suspend fun prepare(): AutoCloseable? {
        val answer = activity.askForScreen() ?: return null
        val projection = LiveService.start(app, answer.resultCode, answer.data!!) ?: return null
        source.projection = projection
        return AutoCloseable {
            source.projection = null
            runCatching { projection.stop() }
            LiveService.stop(app)
        }
    }

    override val source = PhoneScreenSource(app)
    override fun size(display: Long) = LiveSize(1920.0, 1080.0) // no part of a phone's screen can be chosen

    /** Nothing is drawn on the phone: Android marks a shared screen itself, and the stop button is in the notification. */
    override fun outline(what: LiveWhat, onMoved: (LiveArea) -> Unit, onStop: () -> Unit): LiveOutline {
        LiveService.onStop = onStop
        return object : LiveOutline {
            override fun move(area: LiveArea) {}
            override fun stopButton(label: String) {}
            override fun close() { if (LiveService.onStop === onStop) LiveService.onStop = null }
        }
    }

    override fun openPermissionSettings() {}

    override fun keepAwake(): AutoCloseable {
        val release = mutableListOf<() -> Unit>()
        // Android 15 ends the sharing when the phone locks, so the display stays on while something is shown.
        @Suppress("DEPRECATION")
        app.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "KSBeam:live").run {
            setReferenceCounted(false); acquire(CAP_MS); release += { if (isHeld) release() }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) runCatching {
            app.getSystemService(WifiManager::class.java).createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "KSBeam:live").run {
                setReferenceCounted(false); acquire(); release += { if (isHeld) release() }
            }
        }
        return AutoCloseable { release.forEach { it() } }
    }

    override fun deviceName(): String =
        runCatching { Settings.Global.getString(app.contentResolver, Settings.Global.DEVICE_NAME) }.getOrNull()?.takeIf { it.isNotBlank() } ?: Build.MODEL

    private companion object { const val CAP_MS = 6 * 60 * 60 * 1000L }
}

internal class PhoneScreenSource(private val context: Context) : ScreenSource {
    /** For the showing that begins now; Android gives a new one for each. */
    @Volatile var projection: MediaProjection? = null

    override fun permitted() = true // asked each time, in prepare()
    override fun askPermission() {}
    override fun canAddScreen() = false
    override fun windows() = emptyList<LiveWindow>()
    override fun displays() = listOf(0L)
    override fun start(what: LiveWhat, sink: LiveSink): LiveCapture =
        PhoneCapture(context, checkNotNull(projection) { "not allowed" }, sink).apply { start() }
}

/**
 * The shared screen as H.264: a virtual display that draws straight into the phone's encoder. The
 * picture has the shape of what is shown, at most 1920 x 1080; when the phone turns, a new encoder and
 * a new [LiveSink.format] follow. Everything runs on one thread, and [LiveSink.ended] comes once, last.
 */
internal class PhoneCapture(private val context: Context, private val projection: MediaProjection, private val sink: LiveSink) : LiveCapture {
    private val thread = HandlerThread("ks-beam-live-capture").apply { start() }
    private val handler = Handler(thread.looper)
    private val displays = context.getSystemService(DisplayManager::class.java)
    private var virtual: VirtualDisplay? = null
    private var codec: MediaCodec? = null
    private var surface: Surface? = null
    private var size: Pair<Int, Int>? = null
    private var bitRate = BIT_RATE // the last rate the running encoder took; a new one starts with it
    private var over = false

    private val ends = object : MediaProjection.Callback() {
        override fun onStop() = end(LiveEnd.Stopped) // the system's own stop, or the phone was locked
        override fun onCapturedContentResize(width: Int, height: Int) = show(width, height) // Android 14
    }
    private val turns = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) {}
        override fun onDisplayRemoved(id: Int) {}
        override fun onDisplayChanged(id: Int) { if (id == Display.DEFAULT_DISPLAY) metrics()?.let { show(it.widthPixels, it.heightPixels) } }
    }

    fun start() {
        projection.registerCallback(ends, handler)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) displays.registerDisplayListener(turns, handler)
        handler.post { metrics()?.let { show(it.widthPixels, it.heightPixels) } }
    }

    private fun metrics(): DisplayMetrics? {
        @Suppress("DEPRECATION")
        val d = displays.getDisplay(Display.DEFAULT_DISPLAY) ?: return null
        return DisplayMetrics().also { @Suppress("DEPRECATION") d.getRealMetrics(it) }
    }

    private fun show(width: Int, height: Int) {
        if (over || width <= 0 || height <= 0) return
        val now = fit(width, height)
        if (now == size) return
        try {
            val next = encoder(now)
            val input = next.createInputSurface()
            next.start()
            val old = codec
            val oldSurface = surface
            codec = next
            surface = input
            size = now
            val v = virtual
            if (v != null) {
                // The surface first: Android fits the picture to the surface it finds while it resizes.
                v.setSurface(input)
                v.resize(now.first, now.second, DPI)
            } else {
                virtual = projection.createVirtualDisplay(
                    "Kiran Beam", now.first, now.second, DPI, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, input, null, handler,
                )
            }
            release(old, oldSurface)
        } catch (e: Exception) {
            Log.w(TAG, "the screen could not be read", e)
            end(LiveEnd.Failed)
        }
    }

    private fun encoder(size: Pair<Int, Int>): MediaCodec {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, size.first, size.second).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
            setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 10) // the TV asks for one when it needs it
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 200_000) // a still screen: the last picture arrives in full
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) setInteger(MediaFormat.KEY_LATENCY, 1)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        }
        val made = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            made.setCallback(Out(size), handler)
            made.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Exception) {
            made.release()
            throw e
        }
        return made
    }

    private inner class Out(private val size: Pair<Int, Int>) : MediaCodec.Callback() {
        private var head = ByteArray(0)
        override fun onInputBufferAvailable(c: MediaCodec, index: Int) {}
        override fun onOutputFormatChanged(c: MediaCodec, format: MediaFormat) {
            if (over || c !== codec) return
            val sps = format.getByteBuffer("csd-0")?.let { ByteArray(it.remaining()).also(it::get) } ?: return
            val pps = format.getByteBuffer("csd-1")?.let { ByteArray(it.remaining()).also(it::get) } ?: return
            head = sps + pps
            sink.format(LiveFormat(size.first, size.second, bare(sps), bare(pps)))
        }
        override fun onOutputBufferAvailable(c: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            if (over || c !== codec) return
            val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
            val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
            val data = runCatching {
                c.getOutputBuffer(index)?.let { b -> b.position(info.offset); b.limit(info.offset + info.size); ByteArray(info.size).also(b::get) }
            }.getOrNull()
            runCatching { c.releaseOutputBuffer(index, false) }
            if (data == null || data.isEmpty() || config || head.isEmpty()) return
            sink.frame(if (key && firstNal(data) != NAL_SPS) head + data else data, info.presentationTimeUs, key)
        }
        override fun onError(c: MediaCodec, e: MediaCodec.CodecException) {
            if (c !== codec) return
            Log.w(TAG, "the encoder failed", e)
            end(LiveEnd.Failed)
        }
    }

    override fun requestKeyframe() {
        handler.post { runCatching { codec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) } }
    }
    override val topBitRate = BIT_RATE
    override fun setBitRate(bitsPerSecond: Int) {
        handler.post {
            if (over) return@post
            runCatching { codec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bitsPerSecond) }) }
                .onSuccess { bitRate = bitsPerSecond }
                .onFailure { Log.w(TAG, "the encoder kept its rate", it) }
        }
    }
    override fun move(area: LiveArea) {}
    override fun close() { handler.post { end(LiveEnd.Stopped) } }

    private fun end(why: LiveEnd) {
        if (over) return
        over = true
        runCatching { displays.unregisterDisplayListener(turns) }
        runCatching { projection.unregisterCallback(ends) }
        runCatching { virtual?.release() }
        release(codec, surface)
        runCatching { projection.stop() }
        sink.ended(why)
        thread.quitSafely()
    }

    private fun release(c: MediaCodec?, s: Surface?) {
        runCatching { c?.stop() }
        runCatching { c?.release() }
        runCatching { s?.release() }
    }

    internal companion object {
        private const val TAG = "KSBeam"
        private const val DPI = 320
        private const val FPS = 60
        private const val BIT_RATE = 12_000_000
        private const val NAL_SPS = 7

        /** The largest picture of this shape within 1920 x 1080, in even numbers as H.264 needs. */
        fun fit(width: Int, height: Int): Pair<Int, Int> {
            val by = minOf(1.0, 1920.0 / width, 1080.0 / height)
            return ((width * by).toInt() and 1.inv()).coerceAtLeast(2) to ((height * by).toInt() and 1.inv()).coerceAtLeast(2)
        }

        /** Without the start code (00 00 01 or 00 00 00 01). */
        fun bare(nal: ByteArray): ByteArray = nal.copyOfRange(startCode(nal), nal.size)
        fun firstNal(data: ByteArray): Int = data.getOrNull(startCode(data))?.toInt()?.and(0x1f) ?: -1
        private fun startCode(d: ByteArray): Int = when {
            d.size > 4 && d[0].toInt() == 0 && d[1].toInt() == 0 && d[2].toInt() == 0 && d[3].toInt() == 1 -> 4
            d.size > 3 && d[0].toInt() == 0 && d[1].toInt() == 0 && d[2].toInt() == 1 -> 3
            else -> 0
        }
    }
}

/**
 * Android reads the screen only for an app with a foreground service of this kind, which has to run
 * before the [MediaProjection] is taken. Its notification has the stop button. Used on the main thread.
 */
class LiveService : Service() {
    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            onStop?.invoke()
            return START_NOT_STICKY
        }
        val waiting = wanted
        wanted = null
        val projection = runCatching {
            show()
            waiting?.let { getSystemService(MediaProjectionManager::class.java).getMediaProjection(it.code, it.data) }
        }.onFailure { Log.w("KSBeam", "the screen may not be read", it) }.getOrNull()
        waiting?.taken?.complete(projection)
        if (projection == null) stopSelf()
        return START_NOT_STICKY
    }

    private fun show() {
        val (title, stop) = words
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, title, NotificationManager.IMPORTANCE_LOW))
        val immutable = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), immutable)
        val end = PendingIntent.getService(this, 1, Intent(this, LiveService::class.java).setAction(ACTION_STOP), immutable)
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(com.ks.beam.shared.R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentIntent(open)
            .setOngoing(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel), stop, end).build())
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(ID, notification)
        }
    }

    private class Wanted(val code: Int, val data: Intent, val taken: CompletableDeferred<MediaProjection?>)

    internal companion object {
        private const val CHANNEL = "live"
        private const val ID = 2
        private const val ACTION_STOP = "com.ks.beam.live.STOP"
        private var wanted: Wanted? = null
        var words: Pair<String, String> = "Kiran Beam" to "Stop"
        var onStop: (() -> Unit)? = null

        suspend fun start(app: Context, code: Int, data: Intent): MediaProjection? {
            check(code == Activity.RESULT_OK)
            val w = Wanted(code, data, CompletableDeferred())
            wanted = w
            app.startForegroundService(Intent(app, LiveService::class.java))
            return try {
                w.taken.await()
            } catch (e: Throwable) {
                stop(app)
                throw e
            }
        }

        fun stop(app: Context) { app.stopService(Intent(app, LiveService::class.java)) }
    }
}
