package com.ks.beam.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.ks.beam.core.Cast
import com.ks.beam.core.DeviceDescription
import com.ks.beam.core.MediaSource
import com.ks.beam.core.Mime
import com.ks.beam.core.Position
import com.ks.beam.core.Renderer
import com.ks.beam.core.RendererFinder
import com.ks.beam.core.UpnpException
import com.ks.beam.core.live.DevOnlyCodePairing
import com.ks.beam.core.live.LivePairing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface BeamError {
    data object Unsupported : BeamError
    data object Unreadable : BeamError
    data object NoResponse : BeamError
    data class Format(val code: Int) : BeamError
    data class Refused(val code: Int) : BeamError
}

/** The interface's state. Runs network work on Dispatchers.IO; [scope] is the UI's scope. */
class BeamState(
    internal val platform: BeamPlatform,
    private val scope: CoroutineScope,
    private val finder: RendererFinder = RendererFinder(),
    /** How long the device is kept awake for a TV that is paused or does not answer, and for one that has finished. */
    private val restAfterPauseMs: Long = 10 * 60_000L,
    private val restAfterEndMs: Long = 30_000L,
    /** A search that finds nothing is repeated after this pause, at most [searchRepeats] times. */
    private val searchAgainAfterMs: Long = 5_000L,
    private val searchRepeats: Int = 20,
    /** How long a TV may take to ask for the file before the interface explains what may block it. */
    private val explainAfterMs: Long = 5_000L,
    /** Consecutive stopped-at-zero polls after the TV fetched a non-image file before treating it as unplayable. */
    private val refuseAfterStoppedPolls: Int = 3,
    /** Tests only: takes the quick way of showing the screen as a DEV build does, with [pairing] from the typed code. */
    pairing: ((String) -> LivePairing?)? = null,
) {
    var renderers by mutableStateOf(emptyList<Renderer>()); private set
    var searching by mutableStateOf(false); private set
    private var chosen by mutableStateOf<Renderer?>(null)
    /** The renderer to cast to. Choosing one casts a file that is waiting for it ([pendingMedia]). */
    var selected: Renderer?
        get() = chosen
        set(value) {
            chosen = value
            val waiting = pendingMedia
            if (value != null && waiting != null) castMedia(waiting)
        }
    /** A file given before any renderer was chosen (dropped, or opened with KS Beam): cast once one is. */
    var pendingMedia by mutableStateOf<MediaSource?>(null); private set
    var cast by mutableStateOf<Cast?>(null); private set
    var starting by mutableStateOf(false); private set
    var playing by mutableStateOf(false); private set
    var position by mutableStateOf(Position(0, 0)); private set
    /** The TV's volume, 0 to 100; null when it can't be read or set (no RenderingControl). */
    var volume by mutableStateOf<Int?>(null); private set
    var error by mutableStateOf<BeamError?>(null)
    /** The last search found nothing. Stays true while it is repeated, so the explanation can be read. */
    var nothingFound by mutableStateOf(false); private set
    /** The TV took the cast but has not asked for the file: this device may be blocking it. */
    var tvCannotRead by mutableStateOf(false); private set
    val networkHelp: NetworkHelp get() = platform.networkHelp

    var languageChoice by mutableStateOf(platform.settings.languageChoice()); private set
    val language: String get() = resolveLanguage(languageChoice, platform.systemLanguages)

    var themeChoice by mutableStateOf(platform.settings.themeChoice()); private set
    var settingsOpen by mutableStateOf(false)

    /** True while casting or live screen sharing, so update pop-ups wait until the session ends. */
    fun isBusyForUpdate(): Boolean = cast != null || live?.busy == true

    /** "Show on the TV"; null where the platform can't read its screen. A cast and a showing never both run. */
    val live: LiveState? = platform.live?.let { screens ->
        val useTestPairing = pairing != null
        LiveState(
            screens, scope, makeWay = ::makeWay, onStarted = { platform.settings.remember(it) },
            quickAllowed = if (useTestPairing) true else null,
            pairing = pairing ?: DevOnlyCodePairing::create,
            pairerProvider = if (useTestPairing) null else platform::openLivePairer,
        )
    }

    /** Stops a cast for a showing; the answer waits (blocking) until its TV has been told. */
    private fun makeWay(): (Renderer) -> Unit {
        stopCast()
        val before = stopping.toMap()
        return { tv -> before[tv.id]?.let { it.cast.followed = true; it.thread.join(3000) } }
    }

    private var poll: Job? = null
    private var lock: CastLock? = null

    /** When the TV last played or the user last used a control, and whether the file has ended since. */
    private var activeAt = 0L
    private var ended = false
    private fun now() = System.nanoTime() / 1_000_000
    private fun active() { activeAt = now(); ended = false }

    /** The control labels for OS media controls, set by the interface in its language. */
    var labels: CastLabels = CastLabels()
        set(value) {
            if (field == value) return
            field = value
            lock?.changed()
        }

    private val session = object : CastSession {
        override val rendererName get() = (incoming?.first ?: cast?.renderer)?.name.orEmpty()
        override val title get() = (incoming?.second ?: cast?.media)?.name.orEmpty()
        override val playing get() = this@BeamState.playing
        override val position get() = this@BeamState.position
        override val labels get() = this@BeamState.labels
        override val volume get() = this@BeamState.volume
        override val keepAwake get() = now() - activeAt < if (ended) restAfterEndMs else restAfterPauseMs
        override fun setVolume(level: Int) = this@BeamState.setVolume(level)
        override fun togglePlay() = this@BeamState.togglePlay()
        override fun seekBy(delta: Long) = this@BeamState.seekBy(delta)
        override fun seekTo(seconds: Long) = this@BeamState.seekTo(seconds)
        override fun stop() = this@BeamState.stop()
    }

    fun chooseLanguage(choice: LanguageChoice) {
        languageChoice = choice
        platform.settings.setLanguageChoice(choice)
    }

    fun chooseTheme(choice: ThemeChoice) {
        themeChoice = choice
        platform.settings.setThemeChoice(choice)
    }

    private var again: Job? = null
    private var windowFocused: Boolean = true

    /**
     * Searches, and repeats a search that finds nothing: a TV may be starting, or the user may be
     * allowing KS Beam in the system's settings. The repeats end, so a phone left open does not search on.
     */
    fun search() = search(searchRepeats)

    /** Called when the desktop window regains focus (e.g. after allowing Local Network in System Settings). */
    fun onWindowFocused() = onWindowFocusChanged(true)

    /** Backs off active SSDP polling to passive when the window loses focus; resumes immediately on focus. */
    fun onWindowFocusChanged(focused: Boolean) {
        windowFocused = focused
        if (focused) {
            if (renderers.isEmpty()) search(searchRepeats)
        } else {
            again?.cancel()
            again = null
        }
    }

    internal fun nextRetryDelayMs(repeatsLeft: Int): Long? {
        val attempt = searchRepeats - repeatsLeft
        return com.ks.beam.core.SsdpBackoff.nextDelayMs(
            attempt = attempt,
            hasDevices = renderers.isNotEmpty(),
            windowFocused = windowFocused,
            baseDelayMs = searchAgainAfterMs,
            macLocalNetworkHint = networkHelp == NetworkHelp.MacLocalNetwork,
        )
    }

    private fun search(repeats: Int) {
        if (searching) return
        again?.cancel()
        searching = true
        scope.launch {
            val found = mutableListOf<Renderer>()
            try {
                withContext(Dispatchers.IO) {
                    val report = { r: Renderer -> scope.launch { found += r; renderers = mergeRenderers(renderers, r); nothingFound = false }; Unit }
                    platform.extraRenderers.forEach { location ->
                        DeviceDescription.fetch(location)?.let { r ->
                            report(r)
                            // A renderer named for testing is the one to use, whatever else answers.
                            scope.launch { if (selected == null) selected = r }
                        }
                    }
                    // The TV of the last cast is asked directly, beside the search, and chosen at once.
                    val last = platform.settings.rememberedRenderer().takeIf { platform.extraRenderers.isEmpty() }
                    if (last != null) launch {
                        DeviceDescription.fetch(last.location, timeoutMs = 1500)?.takeIf { it.id == last.id }?.let { r ->
                            report(r)
                            scope.launch { if (selected == null) selected = r }
                        }
                    }
                    // The only TV is chosen before the search ends, so a waiting file need not wait for it too.
                    val only = { r: Renderer -> scope.launch { if (selected == null) selected = r }; Unit }
                    platform.searchLock().use { finder.find(onOnly = only, onFound = report) }
                }
            } finally {
                searching = false
                // Drop devices that no longer answer, but keep the one being cast to.
                renderers = renderers.filter { r -> found.any { it.id == r.id } || r.id == cast?.renderer?.id || r.id == live?.tv?.id }
                if (selected != null && renderers.none { it.id == selected?.id }) selected = null
                if (selected == null && renderers.size == 1) selected = renderers.first()
                nothingFound = renderers.isEmpty()
                if (nothingFound && repeats > 0) {
                    val waitMs = nextRetryDelayMs(repeats)
                    if (waitMs != null) {
                        again = scope.launch { delay(waitMs); search(repeats - 1) }
                    }
                }
            }
        }
    }

    fun chooseFileAndCast() {
        scope.launch { castFrom(platform::pickMedia) }
    }

    /** What a new cast has to wait for: the cast it replaces, and the thread telling its TV to stop. */
    private class Stopping(val cast: Cast, val thread: Thread)

    /** The cast stopped last on each TV, by the TV's id; the TV may not have been told yet. */
    private val stopping = mutableMapOf<String, Stopping>()

    /** What the cast that is starting shows, until the TV has taken it. */
    private var incoming: Pair<Renderer, MediaSource>? = null

    /**
     * Takes the platform's cast lock, if it is not held. Without one the cast still runs: Android
     * refuses a foreground service to an app that is not on screen.
     */
    private fun takeLock() {
        if (lock == null) lock = runCatching { platform.castLock(session) }.getOrNull()
    }

    private fun releaseLock() {
        lock?.close()
        lock = null
    }

    /** The cast that is starting: the TV may already play it although [cast] is not set yet. */
    private var opening: Cast? = null

    /** Counts casts and stops, so that a start overtaken by a newer one changes nothing. */
    private var turn = 0

    /**
     * Casts [media] to the chosen renderer: from the file picker, a file dropped on the window, or
     * one opened with KS Beam. With no renderer chosen yet it waits in [pendingMedia].
     */
    /** Casts the file [open] gives (null: the user chose none), or says that it could not be opened. */
    suspend fun castFrom(open: suspend () -> MediaSource?) {
        val media = try {
            open()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = BeamError.Unreadable
            null
        }
        media?.let(::castMedia)
    }

    fun castMedia(media: MediaSource) {
        if (!Mime.isSupported(media.mimeType)) {
            error = BeamError.Unsupported
            return
        }
        val renderer = selected
        if (renderer == null) {
            pendingMedia = media
            return
        }
        pendingMedia = null
        live?.giveWay()
        // A cast is told to stop on its own thread. On the same TV the new one waits for that, also when
        // the user stopped it just before, or the "stop" could arrive after the new file and stop it.
        val replaced = stopCast(next = renderer)
        val previous = stopping[renderer.id]
        previous?.cast?.followed = true
        val mine = turn
        // Taken now, while the app is on screen, and kept when a file replaces another: later the
        // phone may be locked, and Android would refuse it (BM-011).
        incoming = renderer to media
        active()
        takeLock()
        lock?.changed()
        scope.launch {
            if (mine != turn) return@launch
            error = null
            starting = true
            try {
                val c = withContext(Dispatchers.IO) {
                    previous?.thread?.join(3000)
                    live?.awaitStopped()
                    Cast(
                        renderer,
                        media,
                        serverFor = {
                            com.ks.beam.core.MediaServer(
                                com.ks.beam.core.MediaServer.localAddressFor(it.host),
                                onFault = { code -> platform.ledger?.recordFault(code) },
                            )
                        },
                    )
                }
                if (mine != turn) return@launch c.discard()
                opening = c
                withContext(Dispatchers.IO) {
                    try {
                        c.start(stopFirst = previous == null || previous !== replaced || !previous.cast.stopConfirmed)
                    } catch (e: Exception) {
                        c.close(); throw e
                    }
                }
                if (mine != turn) return@launch // stopped or replaced meanwhile, which closed it
                opening = null
                incoming = null
                cast = c
                platform.settings.remember(renderer)
                playing = true
                position = Position(0, 0)
                volume = null
                active()
                takeLock()
                lock?.changed()
                startPolling(c)
                if (c.hasVolume) {
                    volume = runCatching { withContext(Dispatchers.IO) { c.volume() } }.getOrNull()
                    lock?.changed()
                }
            } catch (e: UpnpException) {
                platform.ledger?.recordFault(com.ks.utility.journal.EventCode.DecodeFallback)
                if (mine == turn) error = if (e.code == 714) BeamError.Format(e.code) else BeamError.Refused(e.code)
            } catch (e: Exception) {
                platform.ledger?.recordFault(com.ks.utility.journal.EventCode.ShellHelperTimeout)
                if (mine == turn) error = BeamError.NoResponse
            } finally {
                if (mine == turn) { opening = null; incoming = null; starting = false; if (cast == null) releaseLock() }
            }
        }
    }

    fun togglePlay() {
        if (cast == null) return
        playing = !playing
        active()
        lock?.changed()
        val play = playing
        control { c -> if (play) c.play() else c.pause() }
    }

    fun seekBy(delta: Long) = seekTo(position.seconds + delta)

    /** Sets the TV's own volume (0 to 100), when it has one. */
    fun setVolume(level: Int) {
        if (volume == null) return
        val target = level.coerceIn(0, 100)
        volume = target
        active()
        lock?.changed()
        control { it.setVolume(target) }
    }

    fun changeVolume(delta: Int) { volume?.let { setVolume(it + delta) } }

    fun seekTo(seconds: Long) {
        val max = position.durationSeconds.takeIf { it > 0 } ?: Long.MAX_VALUE
        val target = seconds.coerceIn(0, max)
        position = position.copy(seconds = target)
        active()
        lock?.changed()
        control { it.seek(target) }
    }

    fun stop() { stopCast() }

    /**
     * Stops the cast and waits up to [waitMs] for the TV to be told, for when the app is quitting:
     * the process would otherwise end before the TV hears "stop" and keep reading a closed server.
     */
    fun stopBeforeExit(waitMs: Long = 2000) {
        stopCast()
        live?.stop()
        val end = System.nanoTime() + waitMs * 1_000_000
        stopping.values.forEach { it.thread.join(((end - System.nanoTime()) / 1_000_000).coerceAtLeast(1)) }
        live?.awaitStopped(((end - System.nanoTime()) / 1_000_000).coerceAtLeast(1))
    }

    /** Ends the running cast, or the one that is starting; [next] is the TV of the file that follows, if one does. */
    private fun stopCast(next: Renderer? = null): Stopping? {
        poll?.cancel()
        poll = null
        incoming = null
        if (next == null) releaseLock() // a file that follows keeps it
        turn++
        starting = false
        tvCannotRead = false
        val c = cast ?: opening ?: return null
        cast = null
        opening = null
        playing = false
        volume = null
        // Not on [scope]: stop() also runs while the interface's scope is being cancelled.
        val sameTv = next?.id == c.renderer.id
        val thread = Thread({ runCatching { if (sameTv) c.close() else c.closeForGood() } }, "ks-beam-stop")
        return Stopping(c, thread.apply { start() }).also { stopping[c.renderer.id] = it }
    }

    private fun control(action: (Cast) -> Unit) {
        val c = cast ?: return
        scope.launch {
            try {
                withContext(Dispatchers.IO) { action(c) }
            } catch (e: UpnpException) {
                error = BeamError.Refused(e.code)
            } catch (e: Exception) {
                error = BeamError.NoResponse
            }
        }
    }

    private fun startPolling(c: Cast) {
        poll?.cancel()
        poll = scope.launch {
            var failures = 0
            var last = -1L // the position in the answer before
            var everPlayed = false
            var stoppedBeforePlay = 0
            val since = now()
            while (isActive && cast === c) {
                val result = runCatching { withContext(Dispatchers.IO) { c.position() to c.transportInfo() } }
                if (cast !== c) return@launch
                var refused = false
                result.onSuccess { (p, info) ->
                    val state = info.state
                    if (info.status.equals("ERROR_OCCURRED", ignoreCase = true)) {
                        error = BeamError.Format(714)
                        stopCast()
                        refused = true
                        return@onSuccess
                    }
                    failures = 0
                    position = p
                    // Some Google TVs (Lumio) report STOPPED for a song they play: the position still moves.
                    val moving = last >= 0 && p.seconds > last
                    last = p.seconds
                    if (state == "PLAYING" || moving || p.seconds > 0) everPlayed = true
                    if (!everPlayed && c.fetched && !c.media.mimeType.startsWith("image/") &&
                        (state == "STOPPED" || state == "NO_MEDIA_PRESENT") && p.seconds == 0L && !moving
                    ) {
                        if (++stoppedBeforePlay >= refuseAfterStoppedPolls) {
                            error = BeamError.Format(714)
                            stopCast()
                            refused = true
                            return@onSuccess
                        }
                    } else if (state == "TRANSITIONING" || state == "PLAYING" || moving || p.seconds > 0) {
                        stoppedBeforePlay = 0
                    }
                    // A finished file: some TVs stop, others (Whale OS) report a pause at the end.
                    if (state == "PLAYING" || state == "TRANSITIONING" || moving) active()
                    else ended = state != "PAUSED_PLAYBACK" || (p.durationSeconds > 0 && p.seconds >= p.durationSeconds - 1)
                    when (state) {
                        "PLAYING", "TRANSITIONING" -> playing = true
                        "PAUSED_PLAYBACK" -> playing = false
                        // Finished, or stopped from the TV's own remote.
                        "STOPPED", "NO_MEDIA_PRESENT" -> if (moving) playing = true else if (p.seconds == 0L) playing = false
                    }
                    lock?.changed()
                }.onFailure {
                    if (++failures >= 5) error = BeamError.NoResponse
                    lock?.changed()
                }
                if (refused) return@launch
                tvCannotRead = !c.fetched && now() - since >= explainAfterMs
                delay(1000)
            }
        }
    }

    private fun mergeRenderers(list: List<Renderer>, r: Renderer) =
        (list.filterNot { it.id == r.id } + r).sortedBy { it.name.lowercase() }
}
