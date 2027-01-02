package com.ks.beam.ui

import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable
import com.ks.beam.core.MediaSource
import com.ks.beam.core.Position
import com.ks.beam.core.Renderer

/** Saved settings: java.util.prefs on desktop, SharedPreferences on Android. */
interface SettingsStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
    fun remove(key: String) { putString(key, "") }
}

/** The OS setting that can keep KS Beam from the network without telling it. */
enum class NetworkHelp {
    None,
    /** macOS: Privacy & Security > Local Network. */
    MacLocalNetwork,
    /** Windows Defender Firewall's question (the owner's choice: no rule is added at install). */
    WindowsFirewall,
}

/** What each sender platform provides to the shared interface. */
interface BeamPlatform {
    val settings: SettingsStore

    /** The system's preferred languages, most preferred first, as BCP 47 tags. */
    val systemLanguages: List<String>

    /** Shows the system file picker; null when the user cancels. */
    suspend fun pickMedia(): MediaSource?

    /**
     * Device description addresses to fetch on every search besides SSDP, for testing where
     * multicast cannot reach (emulators): KS_BEAM_RENDERER on desktop, an extra on Android debug builds.
     */
    val extraRenderers: List<String> get() = emptyList()

    /** What the OS may be blocking, explained when no TV is found or a TV does not read the file. */
    val networkHelp: NetworkHelp get() = NetworkHelp.None

    /** Held while searching (Android: a Wi-Fi multicast lock). */
    fun searchLock(): AutoCloseable = AutoCloseable {}

    /**
     * Taken when a cast starts and closed when it ends. While a cast runs this device is the TV's
     * file server, so the platform keeps it reachable: the computer awake, on Android a foreground
     * service and a Wi-Fi lock. It can also show [session] in the OS's media controls.
     */
    fun castLock(session: CastSession): CastLock = CastLock.None

    /** "Show on the TV" (specs/live.md); null hides it. */
    val live: LiveScreens? get() = null

    /** Safe one-time pairing store (ks-sync J-PAKE + OS secret storage); null in tests that supply a mock. */
    val livePairer: com.ks.beam.core.live.LivePairer? get() = null

    /** Opens the safe pairing store off the UI thread; defaults to [livePairer] when provided. */
    fun openLivePairer(): com.ks.beam.core.live.PairerStatus =
        livePairer?.let { com.ks.beam.core.live.PairerStatus.Ready(it) } ?: com.ks.beam.core.live.PairerStatus.Never

    /** Running app version (e.g. `1.9.1`, or `0.0.0` from source). */
    val appVersion: String get() = "0.0.0"

    /** Kiran Beam's shared KS Core `0.39.0` updater; null in tests or DEV builds. */
    val updater: com.ks.utility.appupdate.ui.AppUpdates? get() = null

    /** Local, zero-network issue ledger (Spec 96 §2); null in tests that do not need it. */
    val ledger: com.ks.beam.core.ledger.LocalLedger? get() = null

    /** The OS's own colours (Android 12+: from the wallpaper; Windows: High Contrast); null keeps Kiran Beam's. */
    @Composable
    fun colorScheme(dark: Boolean): ColorScheme? = colorScheme()

    @Composable
    fun colorScheme(): ColorScheme? = null

    /** Called when the resolved app appearance (Dark vs Light) changes, so OS system bars stay in sync. */
    fun onAppearanceChanged(dark: Boolean) {}

    /** Applies [language] to the interface below it (platform-specific resource lookup). */
    @Composable
    fun ProvideLanguage(language: String, content: @Composable () -> Unit)
}

/** A running cast, as the OS's media controls see it. Read and called on the main thread. */
interface CastSession {
    val rendererName: String
    val title: String
    val playing: Boolean
    val position: Position
    /** The control labels in the interface's language. */
    val labels: CastLabels
    /** The TV's volume, 0 to 100; null when it has no volume control. */
    val volume: Int?
    /** False once the TV has not played for a while: the device may sleep until it does again. */
    val keepAwake: Boolean get() = true
    fun setVolume(level: Int)
    fun togglePlay()
    fun seekBy(delta: Long)
    fun seekTo(seconds: Long)
    fun stop()
}

/** Control labels for OS media controls, in the language the interface shows. */
data class CastLabels(
    val castingTo: String = "",
    val play: String = "",
    val pause: String = "",
    val back: String = "",
    val forward: String = "",
    val stop: String = "",
    val channel: String = "",
)

/** What [BeamPlatform.castLock] returns: told when the session changes, closed when the cast ends. */
interface CastLock : AutoCloseable {
    /** The session's playing state, position or labels changed. */
    fun changed() {}

    object None : CastLock {
        override fun close() {}
    }
}

/** The user's language choice. The suite rule: follow the system, allow a choice, remember it. */
enum class LanguageChoice(val saved: String) {
    System("system"),
    English("en"),
    Hindi("hi");

    companion object {
        /** Anything unknown in the saved setting counts as "Same as the system". */
        fun parse(saved: String?): LanguageChoice = entries.firstOrNull { it.saved == saved } ?: System
    }
}

val supportedLanguages = listOf("en", "hi")

/** The user's choice, else the first supported system language, else English. */
fun resolveLanguage(choice: LanguageChoice, preferred: List<String>): String = when (choice) {
    LanguageChoice.English -> "en"
    LanguageChoice.Hindi -> "hi"
    LanguageChoice.System -> preferred
        .map { it.substringBefore('-').substringBefore('_').lowercase() }
        .firstOrNull { it in supportedLanguages }
        ?: "en"
}

/** The user's appearance choice. */
enum class ThemeChoice(val saved: String) {
    System("system"),
    Dark("dark"),
    Light("light");

    companion object {
        fun parse(saved: String?): ThemeChoice = entries.firstOrNull { it.saved == saved } ?: System
    }
}

private const val THEME_KEY = "theme"
fun SettingsStore.themeChoice(): ThemeChoice = ThemeChoice.parse(getString(THEME_KEY))
fun SettingsStore.setThemeChoice(choice: ThemeChoice) = putString(THEME_KEY, choice.saved)

private const val LANGUAGE_KEY = "language"
fun SettingsStore.languageChoice(): LanguageChoice = LanguageChoice.parse(getString(LANGUAGE_KEY))
fun SettingsStore.setLanguageChoice(choice: LanguageChoice) = putString(LANGUAGE_KEY, choice.saved)

/** The TV of the last cast: its id and the address its description was read from. */
internal data class RememberedRenderer(val id: String, val location: String)

private const val LAST_TV_KEY = "lastRenderer"
private const val LAST_TV_ID_KEY = "lastRendererId"

internal fun SettingsStore.rememberedRenderer(): RememberedRenderer? {
    val location = getString(LAST_TV_KEY)?.takeIf { it.startsWith("http://") } ?: return null
    return RememberedRenderer(getString(LAST_TV_ID_KEY)?.takeIf { it.isNotEmpty() } ?: return null, location)
}

internal fun SettingsStore.remember(renderer: Renderer) {
    if (renderer.location.isEmpty() || rememberedRenderer() == RememberedRenderer(renderer.id, renderer.location)) return
    putString(LAST_TV_KEY, renderer.location)
    putString(LAST_TV_ID_KEY, renderer.id)
}
