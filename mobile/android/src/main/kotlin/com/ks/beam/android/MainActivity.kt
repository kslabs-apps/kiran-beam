package com.ks.beam.android

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.LocaleList
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.view.WindowInsetsControllerCompat
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.Dispatchers
import com.ks.beam.ui.rememberBeamState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.ColorScheme
import android.net.Uri
import android.content.Intent
import com.ks.beam.core.MediaSource
import com.ks.beam.ui.BeamApp
import com.ks.beam.ui.BeamPlatform
import com.ks.beam.ui.BeamState
import com.ks.beam.ui.CastLock
import com.ks.beam.ui.CastSession
import com.ks.beam.ui.LiveScreens
import com.ks.beam.ui.SettingsStore
import kotlinx.coroutines.CompletableDeferred

/**
 * The phone app's activity: the sender (the shared interface). The receiver is the separate
 * Google TV app (tv/google-tv); this app is the sender on every device it is installed on.
 */
class MainActivity : ComponentActivity(), BeamPlatform {
    private var pending: CompletableDeferred<MediaSource?>? = null

    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        runCatching { uri?.let { ContentMediaSource.from(contentResolver, it) } }
            .onSuccess { pending?.complete(it) }
            .onFailure { pending?.completeExceptionally(it) }
        pending = null
    }

    // Asked once, when it matters: the notification when the first cast starts (Android 13+).
    private val askPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override val live: LiveScreens by lazy { PhoneLiveScreens(this) }
    override val livePairer: com.ks.beam.core.live.LivePairer by lazy {
        com.ks.beam.core.live.KsSyncPairer(AndroidSecretBox.openStore(this))
    }

    private var answered: CompletableDeferred<ActivityResult>? = null
    private val askScreen = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { answered?.complete(it); answered = null }
    private var notified: CompletableDeferred<Boolean>? = null
    private val askNotify = registerForActivityResult(ActivityResultContracts.RequestPermission()) { notified?.complete(it); notified = null }

    /** Android's own question, one app or the entire screen; null after "Cancel". */
    internal suspend fun askForScreen(): ActivityResult? {
        // The stop button is in the notification, so that is asked first; either answer goes on.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !granted(Manifest.permission.POST_NOTIFICATIONS)) {
            notified?.complete(false)
            CompletableDeferred<Boolean>().also { notified = it; askNotify.launch(Manifest.permission.POST_NOTIFICATIONS) }.await()
        }
        answered?.cancel()
        val answer = CompletableDeferred<ActivityResult>().also { answered = it }
        askScreen.launch(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent())
        return answer.await().takeIf { it.resultCode == RESULT_OK && it.data != null }
    }

    // Android 17 asks before an app reaches the local network: the interface (and its first search)
    // starts once the user has answered.
    private val askLocalNetwork = registerForActivityResult(ActivityResultContracts.RequestPermission()) { show() }

    // Debug builds only: `adb shell am start -n com.ks.beam/.android.MainActivity --es ks.beam.renderer <desc.xml URL>`
    // casts to a renderer that SSDP cannot reach (emulators behind their own NAT).
    override val extraRenderers: List<String>
        get() = if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            listOfNotNull(intent?.getStringExtra("ks.beam.renderer"))
        } else {
            emptyList()
        }

    override val settings: SettingsStore by lazy { PrefsStore(getSharedPreferences("settings", MODE_PRIVATE)) }

    override val systemLanguages: List<String>
        get() = systemLanguageTags()

    override val appVersion: String by lazy {
        runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: "0.0.0"
    }

    override val ledger: com.ks.beam.core.ledger.LocalLedger by lazy {
        com.ks.beam.core.ledger.LocalLedger(
            appDataDir = filesDir.toPath(),
            settings = settings,
            version = appVersion,
            platform = "android",
        )
    }

    @Volatile private var beamState: BeamState? = null
    private val systemBars = SystemBarsSync(
        apply = ::applySystemBars,
        post = { block -> window.decorView.post(block) },
    )

    // The phone app's own APK from KS Beam's releases, never the TV app's.
    override val updater by lazy {
        androidUpdater(this, settings, tv = false, isBusy = { beamState?.isBusyForUpdate() == true })
    }

    private fun applySystemBars(dark: Boolean) {
        val bars = if (dark) SystemBarStyle.dark(Color.TRANSPARENT) else SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        enableEdgeToEdge(bars, bars)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.isAppearanceLightStatusBars = !dark
        controller.isAppearanceLightNavigationBars = !dark
    }

    override fun onAppearanceChanged(dark: Boolean) {
        systemBars.onAppearanceChanged(dark)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        systemBars.onConfigurationChanged()
    }

    override suspend fun pickMedia(): MediaSource? {
        pending?.complete(null)
        val deferred = CompletableDeferred<MediaSource?>()
        pending = deferred
        picker.launch(arrayOf("video/*", "audio/*", "image/*"))
        return deferred.await()
    }

    override fun searchLock(): AutoCloseable {
        val wifi = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
        val lock = wifi.createMulticastLock("ks-beam-ssdp").apply { setReferenceCounted(false); acquire() }
        return AutoCloseable { if (lock.isHeld) lock.release() }
    }

    override fun castLock(session: CastSession): CastLock {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !granted(Manifest.permission.POST_NOTIFICATIONS)) {
            askPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        return CastService.lock(this, session)
    }

    private fun granted(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    @Composable
    override fun ProvideLanguage(language: String, content: @Composable () -> Unit) =
        ProvideAndroidLanguage(language, content)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        takeShared(intent)
        if (Build.VERSION.SDK_INT >= LOCAL_NETWORK_SDK && !granted(LOCAL_NETWORK)) askLocalNetwork.launch(LOCAL_NETWORK) else show()
    }

    private var shown = false

    private fun show() {
        if (shown) return
        shown = true
        setContent {
            val state = rememberBeamState(this)
            beamState = state
            // Back closes Settings and returns to the active cast instead of leaving the app.
            BackHandler(enabled = state.settingsOpen) { state.settingsOpen = false }
            LaunchedEffect(Unit) { updater.onAppOpened() }
            // Files shared to KS Beam from another app are cast like one chosen with the picker.
            LaunchedEffect(state) {
                for (uri in sharedFiles) {
                    state.castFrom { withContext(Dispatchers.IO) { ContentMediaSource.from(contentResolver, uri) } }
                }
            }
            BeamApp(this, state)
        }
    }

    // ---- Sharing to KS Beam (Android's share menu) ----------------------------------------------
    private val sharedFiles = Channel<Uri>(Channel.UNLIMITED)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        takeShared(intent)
    }

    private fun takeShared(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM)
        }
        uri?.let { sharedFiles.trySend(it) }
    }

    /** Material You on Android 12+: adapts to the user's chosen Light/Dark theme. */
    @Composable
    override fun colorScheme(dark: Boolean): ColorScheme? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (dark) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)
        } else null
}

/** Android 17: the permission to reach the local network (not yet named in Build.VERSION_CODES here). */
internal const val LOCAL_NETWORK_SDK = 37
internal const val LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"
