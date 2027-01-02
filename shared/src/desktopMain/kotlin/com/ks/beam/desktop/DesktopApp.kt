package com.ks.beam.desktop

import androidx.compose.runtime.Composable
import org.jetbrains.compose.resources.decodeToImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import java.awt.Toolkit
import androidx.compose.ui.graphics.Color
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.ColorScheme
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.window.FrameWindowScope
import com.ks.beam.ui.BeamState
import com.ks.beam.ui.handleKey
import com.ks.beam.ui.rememberBeamState
import kotlinx.coroutines.channels.Channel
import java.awt.datatransfer.DataFlavor
import java.awt.dnd.DnDConstants
import java.awt.dnd.DropTarget
import java.awt.dnd.DropTargetAdapter
import java.awt.dnd.DropTargetDragEvent
import java.awt.dnd.DropTargetDropEvent
import java.awt.event.WindowEvent
import java.awt.event.WindowFocusListener
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Tray
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.ks.beam.core.MediaSource
import com.ks.beam.core.Mime
import com.ks.beam.core.live.LiveBuild
import com.ks.beam.core.live.LiveSyncNative
import com.ks.beam.desktop.live.KsLive
import com.ks.beam.resources.Res
import com.ks.utility.sync.KsSyncNative
import com.ks.beam.resources.live_showing
import com.ks.beam.resources.live_stop
import com.ks.beam.ui.BeamApp
import com.ks.beam.ui.BeamPlatform
import com.ks.beam.ui.CastLock
import com.ks.beam.ui.CastSession
import com.ks.beam.ui.LiveScreens
import com.ks.beam.ui.NetworkHelp
import com.ks.beam.ui.SettingsStore
import org.jetbrains.compose.resources.stringResource
import com.ks.utility.appupdate.UpdateConfirm
import java.awt.Desktop
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.util.Locale
import java.util.prefs.Preferences

/** A file on disk, read in place. */
class FileMediaSource(private val file: File) : MediaSource {
    override val name: String = file.name
    override val mimeType: String = Mime.forName(file.name) ?: "application/octet-stream"
    override val length: Long get() = file.length()
    override fun openAt(offset: Long): InputStream =
        FileInputStream(file).apply { if (offset > 0) channel.position(offset) }
}

private class PrefsSettings : SettingsStore {
    private val prefs = Preferences.userRoot().node(if (LiveBuild.DEV) "com/ks/beam-dev" else "com/ks/beam")
    override fun getString(key: String): String? = prefs.get(key, null)
    override fun putString(key: String, value: String) {
        prefs.put(key, value)
        prefs.flush()
    }
    override fun remove(key: String) {
        prefs.remove(key)
        prefs.flush()
    }
}

private class DesktopPlatform(
    override val systemLanguages: List<String>,
    private val keepAwake: () -> AutoCloseable,
    override val networkHelp: NetworkHelp,
    private val mediaSession: (CastSession) -> CastLock?,
    override val live: LiveScreens?,
) : BeamPlatform {
    override val settings: SettingsStore = PrefsSettings()
    @Volatile private var cachedPairer: com.ks.beam.core.live.LivePairer? = null

    /** Never probes PowerShell/Keychain at startup; transient failures are not cached so retries work. */
    override fun openLivePairer(): com.ks.beam.core.live.PairerStatus {
        cachedPairer?.let { return com.ks.beam.core.live.PairerStatus.Ready(it) }
        if (!com.ks.beam.core.live.LiveSyncNative.ensureLoaded()) return com.ks.beam.core.live.PairerStatus.Never
        return synchronized(this) {
            cachedPairer?.let { return@synchronized com.ks.beam.core.live.PairerStatus.Ready(it) }
            try {
                val store = DesktopSecretBox.openStore() ?: return@synchronized com.ks.beam.core.live.PairerStatus.Never
                val pairer = com.ks.beam.core.live.KsSyncPairer(store)
                cachedPairer = pairer
                com.ks.beam.core.live.PairerStatus.Ready(pairer)
            } catch (e: Exception) {
                com.ks.beam.core.live.PairerStatus.UnavailableNow(e.message)
            }
        }
    }
    override val extraRenderers: List<String> = listOfNotNull(System.getenv("KS_BEAM_RENDERER")?.takeIf { it.isNotBlank() })
    var window: Frame? = null

    /** Stops a running cast before the updater quits the app for its installer. */
    var beforeQuit: () -> Unit = {}
    var isBusy: () -> Boolean = { false }

    override val appVersion: String = desktopAppVersion()

    override val ledger: com.ks.beam.core.ledger.LocalLedger? = DesktopSecretBox.storeDirectory()?.let { dir ->
        val os = System.getProperty("os.name").orEmpty()
        val platformName = when {
            os.startsWith("Mac") -> "macos"
            os.startsWith("Windows") -> "windows"
            else -> "linux"
        }
        com.ks.beam.core.ledger.LocalLedger(
            appDataDir = dir.toPath(),
            settings = settings,
            version = appVersion,
            platform = platformName,
        )
    }

    // Not during the start-up check (CI): it makes no internet request. A DEV build stands beside the
    // released app and must not install that one.
    override val updater = if (!LiveBuild.DEV && System.getenv("KS_BEAM_SMOKE_TEST").isNullOrBlank()) {
        desktopUpdater(settings, beforeQuit = { beforeQuit() }, isBusy = { isBusy() })
    } else null

    override suspend fun pickMedia(): MediaSource? {
        // Runs on the Swing thread (Compose's main dispatcher); the modal dialog keeps events flowing.
        val dialog = FileDialog(window, null as String?, FileDialog.LOAD)
        dialog.isMultipleMode = false
        dialog.isVisible = true
        val file = dialog.files.firstOrNull() ?: return null
        return FileMediaSource(file)
    }

    // While a cast runs this computer is the TV's file server: the OS must not sleep.
    override fun castLock(session: CastSession): CastLock {
        val awake = AwakeWhile(keepAwake)
        awake.set(session.keepAwake)
        val media = mediaSession(session)
        return object : CastLock {
            override fun changed() {
                awake.set(session.keepAwake)
                media?.changed()
            }
            override fun close() {
                media?.close()
                awake.close()
            }
        }
    }

    /** Windows High Contrast: black, white and yellow, as the system's contrast themes are. */
    @Composable
    override fun colorScheme(): ColorScheme? =
        if (Toolkit.getDefaultToolkit().getDesktopProperty("win.highContrast.on") == true) HighContrast else null

    @Composable
    override fun ProvideLanguage(language: String, content: @Composable () -> Unit) {
        // Compose resources follow the JVM's default locale on desktop; key() rebuilds the subtree
        // so every text is looked up again in the new language.
        remember(language) { Locale.setDefault(Locale.forLanguageTag(language)) }
        key(language) { content() }
    }
}

/** Holds [take]'s keep-awake while it is wanted: released when the TV rests, taken again when it plays. */
internal class AwakeWhile(private val take: () -> AutoCloseable) : AutoCloseable {
    private var held: AutoCloseable? = null

    fun set(wanted: Boolean) {
        if (wanted && held == null) held = take()
        if (!wanted) close()
    }

    override fun close() {
        held?.close()
        held = null
    }
}

/** What each desktop OS adds to the shared window; set by the entry point in its platform folder. */
class DesktopOptions(
    /** The OS's preferred languages, most preferred first. */
    val systemLanguages: List<String>,
    /** Keeps the OS from sleeping until closed. */
    val keepAwake: () -> AutoCloseable = { AutoCloseable {} },
    /** The OS's media controls for a running cast (macOS: Now Playing and the media keys). */
    val mediaSession: (CastSession) -> CastLock? = { null },
    /** What this OS may be blocking, explained when no TV is found or a TV does not read the file. */
    val networkHelp: NetworkHelp = NetworkHelp.None,
    /** Room for a title bar drawn over the content (macOS). */
    val contentPadding: PaddingValues = PaddingValues(),
    /** Called once with the window: native styling. */
    val onWindow: (ComposeWindow) -> Unit = {},
    /** The OS's menu bar (macOS). */
    val menuBar: (@Composable FrameWindowScope.(BeamState) -> Unit)? = null,
    /** "Show on the TV" (macOS so far); null hides it. */
    val live: LiveScreens? = null,
    /** Shortcuts the OS adds to the shared keys (Windows: Ctrl+O). */
    val extraKeys: (KeyEvent, BeamState) -> Boolean = { _, _ -> false },
)

/**
 * Files to cast that arrive from outside the window: opened with KS Beam (Finder, Explorer), dropped
 * on the Dock icon, or handed over by a second launch (Windows). The window casts each in turn.
 */
object OpenedFiles {
    private val files = Channel<File?>(Channel.UNLIMITED)
    fun open(file: File) { files.trySend(file) }
    /** A second launch with no file: the window just comes to the front. */
    fun bringToFront() { files.trySend(null) }
    internal suspend fun next(): File? = files.receive()
    /** For the Windows module's single-instance test. */
    suspend fun nextForTest(): File? = next()
}

/** "Kiran Beam DEV" for a DEV build, so nobody takes it for the released app. */
val desktopAppName: String = if (LiveBuild.DEV) "Kiran Beam DEV" else "Kiran Beam"

/** Starts the desktop app with what [options] adds for this OS. */
fun runDesktopApp(options: DesktopOptions) {
    // A Mac update keeps the previous app until this one has shown that it started (ks-core's
    // specs/app-update.md, "Keeping the previous app"); nothing happens without a pending update.
    runCatching { UpdateConfirm.onStart() }
    val platform = DesktopPlatform(options.systemLanguages, options.keepAwake, options.networkHelp, options.mediaSession, options.live)
    application {
        val state = rememberBeamState(platform)
        platform.beforeQuit = state::stopBeforeExit
        platform.isBusy = { state.cast != null || state.live?.busy == true }
        // Quitting (closing the window, or the app menu's Quit on macOS) tells the TV to stop first.
        LaunchedEffect(state) {
            runCatching {
                if (Desktop.getDesktop().isSupported(Desktop.Action.APP_QUIT_HANDLER)) {
                    Desktop.getDesktop().setQuitHandler { _, response -> state.stopBeforeExit(); response.performQuit() }
                }
            }
        }
        // In the system's menu bar while the screen is shown, so the stop is there in every app.
        val live = state.live
        val icon = appIcon
        if (live != null && icon != null && live.busy) platform.ProvideLanguage(state.language) {
            Tray(icon = icon, tooltip = stringResource(Res.string.live_showing, live.tv?.name.orEmpty()), menu = {
                Item(stringResource(Res.string.live_stop), onClick = live::stop)
            })
        }
        Window(
            onCloseRequest = { state.stopBeforeExit(); exitApplication() },
            title = desktopAppName,
            // KS Beam's own icon in the title bar and the taskbar (never the Kotlin logo).
            icon = appIcon,
            state = rememberWindowState(size = DpSize(560.dp, 680.dp)),
            onPreviewKeyEvent = { state.handleKey(it) || options.extraKeys(it, state) },
        ) {
            platform.window = window
            DisposableEffect(window, state) {
                val focusListener = object : WindowFocusListener {
                    override fun windowGainedFocus(e: WindowEvent) = state.onWindowFocusChanged(true)
                    override fun windowLostFocus(e: WindowEvent) = state.onWindowFocusChanged(false)
                }
                window.addWindowFocusListener(focusListener)
                onDispose { window.removeWindowFocusListener(focusListener) }
            }
            LaunchedEffect(window) {
                options.onWindow(window)
                UpdateConfirm.confirmStartup()
                platform.updater?.onAppOpened()
                acceptDroppedFiles(window)
                smokeTest(options)
            }
            LaunchedEffect(state) {
                while (true) {
                    val file = OpenedFiles.next()
                    window.isMinimized = false
                    window.toFront()
                    if (file != null) state.castMedia(FileMediaSource(file))
                }
            }
            options.menuBar?.let { menu -> platform.ProvideLanguage(state.language) { menu(state) } }
            BeamApp(platform, state, options.contentPadding)
        }
    }
}

/** A file dropped anywhere on the window is cast like one chosen with the picker. */
private fun acceptDroppedFiles(window: ComposeWindow) {
    val target = object : DropTargetAdapter() {
        override fun dragEnter(e: DropTargetDragEvent) {
            if (e.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) e.acceptDrag(DnDConstants.ACTION_COPY) else e.rejectDrag()
        }

        override fun drop(e: DropTargetDropEvent) {
            if (!e.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) return e.rejectDrop()
            e.acceptDrop(DnDConstants.ACTION_COPY)
            @Suppress("UNCHECKED_CAST")
            val files = runCatching { e.transferable.getTransferData(DataFlavor.javaFileListFlavor) as List<File> }.getOrDefault(emptyList())
            files.firstOrNull { it.isFile }?.let(OpenedFiles::open)
            e.dropComplete(files.isNotEmpty())
        }
    }
    // Compose draws into a child component; AWT gives a drop to the nearest component with a target.
    DropTarget(window, DnDConstants.ACTION_COPY, target, true)
    DropTarget(window.contentPane, DnDConstants.ACTION_COPY, target, true)
    window.contentPane.components.forEach { DropTarget(it, DnDConstants.ACTION_COPY, target, true) }
}

/**
 * CI's start-up check of a packaged build (`KS_BEAM_SMOKE_TEST=<file>`): once the window is up, the
 * keep-awake is taken and released (the native calls through JNA), both live native libraries
 * (`kslive` via JNA and `ks_sync` via JNI) are loaded and exercised harmlessly, "ok" is written to
 * the file and the app quits. Never set in normal use.
 */
private fun smokeTest(options: DesktopOptions) {
    val path = System.getenv("KS_BEAM_SMOKE_TEST")?.takeIf { it.isNotBlank() } ?: return
    val result = runCatching {
        options.keepAwake().close()
        checkNotNull(appIcon) { "the window icon is missing" }
        // Harmless, non-prompting native checks for ProGuard-shrunk release bundles.
        KsLive.load().ks_live_can_add_screen()
        check(LiveSyncNative.ensureLoaded()) { "ks_sync native library did not load" }
        val pin = KsSyncNative.newPin()
        try {
            check(pin.size == 6 && pin.all { it.toInt() in '0'.code..'9'.code }) { "ks_sync newPin returned invalid PIN" }
        } finally {
            pin.fill(0)
        }
        // macOS: Now Playing starts and stops (it returns null if its native calls fail).
        if (System.getProperty("os.name").startsWith("Mac")) {
            val media = options.mediaSession(SmokeSession) ?: error("Now Playing did not start")
            media.changed()
            media.close()
        }
    }.fold({ "ok" }, { "start-up check failed: $it" })
    File(path).writeText(result)
    kotlin.system.exitProcess(if (result == "ok") 0 else 1)
}

private val HighContrast = darkColorScheme(
    primary = Color(0xFFFFFF00),
    onPrimary = Color.Black,
    secondaryContainer = Color.Black,
    onSecondaryContainer = Color.White,
    background = Color.Black,
    onBackground = Color.White,
    surface = Color.Black,
    onSurface = Color.White,
    surfaceVariant = Color.Black,
    onSurfaceVariant = Color.White,
    outline = Color.White,
)

/** A still cast for the start-up check. */
private object SmokeSession : CastSession {
    override val rendererName = "Smoke test"
    override val title = "smoke.mp4"
    override val playing = false
    override val position = com.ks.beam.core.Position(0, 0)
    override val labels = com.ks.beam.ui.CastLabels()
    override val volume: Int? = null
    override fun setVolume(level: Int) {}
    override fun togglePlay() {}
    override fun seekBy(delta: Long) {}
    override fun seekTo(seconds: Long) {}
    override fun stop() {}
}

/** KS Beam's icon (the launcher artwork) for the window and the taskbar. */
private val appIcon: BitmapPainter? by lazy {
    DesktopPlatform::class.java.getResourceAsStream("/ks-beam-icon.png")?.use { BitmapPainter(it.readAllBytes().decodeToImageBitmap()) }
}
