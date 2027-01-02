package com.ks.beam.tv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.session.MediaSession
import com.ks.beam.core.receiver.ReceiverRetry

/**
 * The receiver, kept running in the background from the moment KS Beam is opened until the TV
 * restarts (the owner's choice, specs/plan-per-platform.md, step 3). It owns the player
 * ([ExoTarget]), the DLNA receiver (specs/receiver.md) and a Media3 session, so the remote's media
 * keys, Google Assistant and the TV's now-playing card reach the player. [ReceiverActivity] only
 * shows its state; when a cast arrives while another app is on screen, the service brings it forward.
 */
class ReceiverService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var starter: ReceiverRetry? = null
    private var session: MediaSession? = null
    private var connectivity: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var retryCount = 0

    private val retryStart = object : Runnable {
        override fun run() {
            val s = starter ?: return
            if (s.isRunning) return
            ensureReceiverStarted()
            if (!s.isRunning && retryCount++ < MAX_START_RETRIES) {
                main.postDelayed(this, RETRY_DELAY_MS)
            }
        }
    }

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        val t = ExoTarget(this, onLoad = { live?.stopAndRelease() }) { now ->
            showing = now
            if (now != null && !visible) bringToFront()
        }
        target = t
        // Without "Display over other apps" KS Beam cannot come forward from the background; a
        // video that starts then waits, paused, until KS Beam is opened (the sender shows paused).
        t.player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                val p = t.player
                if (isPlaying && !visible && p.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO) && !Settings.canDrawOverlays(this@ReceiverService)) {
                    p.pause()
                    held = true
                }
            }
        })
        ensureLive(t)
        session = MediaSession.Builder(this, t.player).setSessionActivity(openActivity()).build()
        val ledger = com.ks.beam.core.ledger.LocalLedger(
            appDataDir = filesDir.toPath(),
            settings = com.ks.beam.android.PrefsStore(getSharedPreferences("settings", MODE_PRIVATE)),
            version = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: "0.0.0",
            platform = "google-tv",
        )
        starter = ReceiverRetry(
            tryStart = {
                val currentLive = ensureLive(t)
                startReceiver(
                    this,
                    tvName(this),
                    t,
                    currentLive?.port,
                    pairPort = { currentLive?.pairPort },
                    onFault = { code -> ledger.recordFault(code) },
                )
            },
            onState = { up ->
                main.post {
                    online = up
                    if (!up && retryCount < MAX_START_RETRIES) {
                        main.removeCallbacks(retryStart)
                        main.postDelayed(retryStart, RETRY_DELAY_MS)
                    } else if (up) {
                        main.removeCallbacks(retryStart)
                    }
                }
            },
        )
        watchNetwork()
        goForeground()
        ensureReceiverStarted()
    }

    private fun ensureLive(t: ExoTarget): LiveView? {
        live?.let { return it }
        val created = LiveView.create(this) {
            t.stop() // never both
            if (!visible) bringToFront()
        }
        if (created != null) {
            if (Looper.myLooper() == Looper.getMainLooper()) live = created else main.post { live = created }
        }
        return created
    }

    private fun ensureReceiverStarted() {
        target?.let { ensureLive(it) }
        starter?.ensureStarted()
    }

    private fun watchNetwork() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        connectivity = cm
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = ensureReceiverStarted()
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = ensureReceiverStarted()
        }
        networkCallback = cb
        runCatching { cm.registerDefaultNetworkCallback(cb) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground()
        // On cold start Wi-Fi or LiveView may not have been ready in onCreate; retry idempotently.
        ensureReceiverStarted()
        // Started again only by the activity; if the system ends the service it stays ended until
        // KS Beam is opened, as decided (no start at boot).
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        main.removeCallbacks(retryStart)
        networkCallback?.let { cb -> runCatching { connectivity?.unregisterNetworkCallback(cb) } }
        networkCallback = null
        connectivity = null
        running = null
        val receiver = starter?.stop()
        starter = null
        receiver?.let { r -> Thread { r.close() }.start() }
        live?.close()
        live = null
        session?.release()
        target?.release()
        target = null
        showing = null
        super.onDestroy()
    }

    private fun openActivity(): PendingIntent = PendingIntent.getActivity(
        this, 0,
        Intent(this, ReceiverActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun bringToFront() {
        // Allowed from a foreground service only where the system permits it; otherwise the cast
        // still plays its sound and shows once KS Beam is opened.
        runCatching { startActivity(Intent(this, ReceiverActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)) }
            .onFailure { Log.w("KSBeam", "could not bring the receiver forward", it) }
    }

    private fun goForeground() {
        running = this
        val manager = getSystemService(NotificationManager::class.java)
        val title = readyLabel.ifBlank { applicationInfo.loadLabel(packageManager).toString() }
        manager.createNotificationChannel(NotificationChannel(CHANNEL, title, NotificationManager.IMPORTANCE_MIN))
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(com.ks.beam.shared.R.drawable.ic_notification)
            .setContentTitle(applicationInfo.loadLabel(packageManager).toString())
            .setContentText(readyLabel)
            .setContentIntent(openActivity())
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val CHANNEL = "receiver"
        private const val NOTIFICATION_ID = 1
        private const val RETRY_DELAY_MS = 2_000L
        private const val MAX_START_RETRIES = 30
        private var running: ReceiverService? = null

        /** The player, while the service runs; read by the activity on the main thread. */
        var target by mutableStateOf<ExoTarget?>(null)
            private set
        /** Live screens from a computer or phone (specs/live.md); null in a build that takes none. */
        var live by mutableStateOf<LiveView?>(null)
            private set
        /** What the TV shows: the ready screen (null), a video or song, a photo, or why it can't play. */
        var showing by mutableStateOf<NowShowing?>(null)
            private set
        /** False when the TV has no network address to receive on. */
        var online by mutableStateOf(true)
            private set
        /** Whether [ReceiverActivity] is on screen. */
        var visible = false

        /** A video paused because KS Beam was not on screen and could not come forward. */
        private var held = false

        /** KS Beam is on screen again: a held video plays. */
        fun resumeHeld() {
            if (!held) return
            held = false
            target?.player?.play()
        }

        /** "Ready to receive" in the app's language, for the service's notification. */
        var readyLabel: String = ""
            set(value) {
                if (field == value) return
                field = value
                running?.goForeground()
            }

        fun start(context: Context) {
            context.startForegroundService(Intent(context, ReceiverService::class.java))
        }
    }
}
