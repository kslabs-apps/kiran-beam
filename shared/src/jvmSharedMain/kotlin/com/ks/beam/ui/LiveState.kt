package com.ks.beam.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.ks.beam.core.Renderer
import com.ks.beam.core.live.DevOnlyCodePairing
import com.ks.beam.core.live.LiveArea
import com.ks.beam.core.live.LiveCast
import com.ks.beam.core.live.LivePairer
import com.ks.beam.core.live.LivePairing
import com.ks.beam.core.live.LiveResult
import com.ks.beam.core.live.LiveWay
import com.ks.beam.core.live.LiveWhat
import com.ks.beam.core.live.LiveWindow
import com.ks.beam.core.live.PairAttempt
import com.ks.beam.core.live.PairerStatus
import com.ks.beam.core.live.ScreenSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What a platform adds so that its screen can be shown on the TV (specs/live.md, section 5). */
interface LiveScreens {
    /** Opens the system's own panel that makes a TV a second screen (Windows' wireless display); null where there is none. */
    val connectSecondScreen: (() -> Unit)? get() = null

    /** What can be chosen here. A phone has one: Android itself asks whether one app or everything is shared. */
    val choices: List<LiveChoice> get() = LiveChoice.entries
    /** The interface's words for what the platform shows itself (the phone's notification). */
    fun labels(title: String, stop: String) {}
    /** The last step before the TV is asked, on the interface's thread: null when the user said no. Closed when the showing is over, or never began. */
    suspend fun prepare(): AutoCloseable? = AutoCloseable {}
    /** Reads the screen. Asked for only after the entry was opened, and never on the interface's thread. */
    val source: ScreenSource
    /** The size of [display] in points. */
    fun size(display: Long): LiveSize
    /** Draws the orange outline around [what]; it is never in the picture the TV gets. */
    fun outline(what: LiveWhat, onMoved: (LiveArea) -> Unit, onStop: () -> Unit): LiveOutline
    fun openPermissionSettings()
    /** Keeps the computer and its display awake until closed. */
    fun keepAwake(): AutoCloseable
    /** The name the TV shows for this computer. Not for the interface's thread. */
    fun deviceName(): String
}

data class LiveSize(val width: Double, val height: Double)

interface LiveOutline : AutoCloseable {
    fun move(area: LiveArea)
    /** Adds the stop button that stays on screen while the TV shows something. */
    fun stopButton(label: String)
}

enum class LiveChoice { Window, Part, Whole, SecondScreen }

enum class LivePhase {
    Choosing,
    /** Start was tapped without the Screen Recording permission: says why, before the system asks. */
    Permission,
    /** The system has asked, now or earlier. */
    PermissionAsked,
    Starting,
    Showing,
}

/** Whether a second screen can be had with this TV. */
enum class SecondScreen { Offered, /** The system connects the TV itself. */ BySystem, TooLate, NotOnThisComputer }

/**
 * "Show on the TV": what the user chose, and the one showing that runs. Read and called on the
 * interface's thread; slow work runs on Dispatchers.IO. [makeWay] ends a running cast and gives what
 * to wait for (blocking) before the TV may be asked for something new.
 */
class LiveState(
    private val screens: LiveScreens,
    private val scope: CoroutineScope,
    private val makeWay: () -> (Renderer) -> Unit = { {} },
    private val onStarted: (Renderer) -> Unit = {},
    private val pairer: LivePairer? = null,
    private val quickAllowed: Boolean? = null,
    private val pairing: (String) -> LivePairing? = DevOnlyCodePairing::create,
    private val pairerProvider: (() -> PairerStatus)? = null,
) {
    /** The TV the entry was opened for; null while it is closed. */
    var tv by mutableStateOf<Renderer?>(null); private set
    var phase by mutableStateOf(LivePhase.Choosing); private set
    /** Null while the TV is asked. */
    var way by mutableStateOf<LiveWay?>(null); private set
    var second by mutableStateOf(SecondScreen.NotOnThisComputer); private set
    var choice by mutableStateOf(LiveChoice.Window); private set
    /** The windows that can be shown; null until they are known (never without the permission). */
    var windows by mutableStateOf<List<LiveWindow>?>(null); private set
    var window by mutableStateOf<LiveWindow?>(null)
    /** False when the system does not let us read the screen; null until it was asked. */
    var permitted by mutableStateOf<Boolean?>(null); private set
    var displays by mutableStateOf(emptyList<Long>()); private set
    var display by mutableStateOf<Long?>(null); private set
    /** The part to show, in points of [display]. */
    var area by mutableStateOf<LiveArea?>(null); private set
    var code by mutableStateOf(""); private set
    /** The connection is lost just now and tried again. */
    var lost by mutableStateOf(false); private set
    /** The movable frame of [LiveChoice.Part] is on the screen. */
    var frameShown by mutableStateOf(false); private set
    /** Why the last showing ended. */
    var result by mutableStateOf<LiveResult?>(null); private set
    /** True when the chosen TV is already paired with this device (no code needed). */
    var paired by mutableStateOf(false); private set
    /** True when the OS secure store failed transiently and can be retried. */
    var storeUnavailable by mutableStateOf(false); private set

    private var activePairer: LivePairer? = pairer
    private var pairedAuthFailures = 0

    /** The outline's stop button, in the interface's language. */
    var stopLabel: String = ""

    val choices: List<LiveChoice> get() = screens.choices
    /** A phone's screen: one choice, and the system asks what of it. */
    val phone: Boolean get() = choices.size == 1

    fun label(title: String, stop: String) {
        stopLabel = stop
        screens.labels(title, stop)
    }

    val busy: Boolean get() = phase == LivePhase.Starting || phase == LivePhase.Showing
    val needsCode: Boolean get() = way == LiveWay.Quick && !bySystem && !paired
    /** The choice is a second screen that the system connects: Start only opens its own panel. */
    val bySystem: Boolean get() = choice == LiveChoice.SecondScreen && second == SecondScreen.BySystem
    val canStart: Boolean
        get() = phase == LivePhase.Choosing && (way == LiveWay.Quick || way == LiveWay.Slow) &&
            // Without the permission Start explains that first, whatever else is still to be filled in.
            (bySystem || permitted == false || permitted == true && complete)
    private val complete: Boolean
        get() = (!needsCode || code.length == CODE_DIGITS) && when (choice) {
            LiveChoice.Window -> window != null
            LiveChoice.Part, LiveChoice.Whole -> display != null
            LiveChoice.SecondScreen -> second == SecondScreen.Offered || bySystem
        }

    private var cast: LiveCast? = null
    /** The showing that ended last; the TV may not have been told yet. */
    private var closing: LiveCast? = null
    private var outline: LiveOutline? = null
        set(value) { field = value; frameShown = value != null && choice == LiveChoice.Part }
    private var awake: AutoCloseable? = null
    /** Counts starts, stops and openings, so that a late answer changes nothing. */
    private var turn = 0

    /** Opens the entry for [renderer]. Only now anything of the screen capture is loaded. */
    fun open(renderer: Renderer) {
        if (busy) return
        val mine = ++turn
        tv = renderer
        phase = LivePhase.Choosing
        result = null
        way = null
        code = ""
        paired = false
        storeUnavailable = false
        pairedAuthFailures = 0
        choice = screens.choices.first()
        scope.launch {
            val found = withContext(Dispatchers.IO) { runCatching { screens.source.displays() }.getOrDefault(emptyList()) }
            if (mine != turn) return@launch
            displays = found
            if (display !in found) { display = found.firstOrNull(); area = null }
            if (area == null) area = display?.let { firstPart(screens.size(it)) }
            loadWindows()
        }
        scope.launch {
            val opened = withContext(Dispatchers.IO) {
                val status = when {
                    pairer != null -> PairerStatus.Ready(pairer)
                    pairerProvider != null -> runCatching { pairerProvider.invoke() }.getOrElse { PairerStatus.UnavailableNow(it.message) }
                    else -> PairerStatus.Never
                }
                val resolvedPairer = (status as? PairerStatus.Ready)?.pairer
                val allowQuick = resolveAllowQuick(quickAllowed, status)
                val isAlreadyPaired = resolvedPairer?.let { runCatching { it.isPaired(renderer.id) }.getOrDefault(false) } == true
                val asked = LiveWay.of(renderer, allowQuick)
                val can = runCatching { screens.source.canAddScreen() }.getOrDefault(false)
                val transientError = status is PairerStatus.UnavailableNow && renderer.livePort != null
                Triple(resolvedPairer to isAlreadyPaired, asked to can, transientError)
            }
            if (mine != turn) return@launch
            activePairer = opened.first.first
            paired = opened.first.second
            val (asked, can) = opened.second
            way = asked
            storeUnavailable = opened.third
            second = if (screens.connectSecondScreen != null) SecondScreen.BySystem else if (!can) SecondScreen.NotOnThisComputer else if (asked == LiveWay.Quick) SecondScreen.Offered else SecondScreen.TooLate
        }
    }

    /** Retries opening the OS secure store after a transient error. */
    fun retryStore() {
        val current = tv ?: return
        if (busy) return
        open(current)
    }

    /** Back to the list of TVs. */
    fun leave() {
        if (busy) return
        turn++
        hideOutline()
        tv = null
        result = null
    }

    fun choose(to: LiveChoice) {
        if (busy || (to == LiveChoice.SecondScreen && second != SecondScreen.Offered && second != SecondScreen.BySystem)) return
        choice = to
        result = null
        if (to == LiveChoice.Part) showFrame() else hideOutline()
    }

    fun chooseDisplay(to: Long) {
        if (busy || to == display || to !in displays) return
        display = to
        area = firstPart(screens.size(to))
        hideOutline()
        if (choice == LiveChoice.Part) showFrame()
    }

    fun typeCode(text: String) { code = text.filter { it in '0'..'9' }.take(CODE_DIGITS) }

    /** Reads the list of windows again: some open and close while the entry is open. */
    fun refreshWindows() { scope.launch { loadWindows() } }

    private suspend fun loadWindows() {
        val (allowed, list) = withContext(Dispatchers.IO) {
            runCatching { screens.source.permitted() }.getOrDefault(false).let { ok ->
                ok to if (ok) runCatching { screens.source.windows() }.getOrDefault(emptyList()) else null
            }
        }
        permitted = allowed
        windows = list
        if (!busy) window = list?.firstOrNull { it.id == window?.id }
    }

    /** Moves (and resizes) the part, by the keyboard: [dx] and [dy] move it, [dw] and [dh] make it larger. */
    fun nudge(dx: Double = 0.0, dy: Double = 0.0, dw: Double = 0.0, dh: Double = 0.0) {
        val a = area ?: return
        val size = screens.size(display ?: return)
        val b = LiveArea(a.x + dx, a.y + dy, a.width + dw, a.height + dh).inside(size)
        outline?.move(b)
        moved(b)
    }

    private fun moved(to: LiveArea) {
        area = to
        if (busy) cast?.move(to)
    }

    fun start() {
        if (bySystem) { if (canStart) screens.connectSecondScreen?.invoke(); return }
        if (!canStart) return
        val mine = ++turn
        result = null
        scope.launch {
            // Asked again: it can be taken back in the system's settings at any time.
            val ok = withContext(Dispatchers.IO) { runCatching { screens.source.permitted() }.getOrDefault(false) }
            if (mine != turn) return@launch
            permitted = ok
            when {
                !ok -> phase = LivePhase.Permission
                !complete -> loadWindows()
                else -> {
                    val prepared = runCatching { screens.prepare() }.getOrNull() ?: run {
                        if (mine == turn && phone) result = LiveResult.NothingShared
                        return@launch
                    }
                    if (mine != turn || !begin(prepared)) prepared.close()
                }
            }
        }
    }

    /** The user has read why: now the system's question may come. */
    fun askPermission() {
        if (phase != LivePhase.Permission) return
        phase = LivePhase.PermissionAsked
        scope.launch(Dispatchers.IO) { runCatching { screens.source.askPermission() } }
    }

    fun openPermissionSettings() = screens.openPermissionSettings()

    /** The way on after "Don't Allow", and after allowing it: back to the choices. */
    fun leavePermission() {
        if (phase != LivePhase.Permission && phase != LivePhase.PermissionAsked) return
        phase = LivePhase.Choosing
        refreshWindows()
    }

    /** False when nothing began; [prepared] is then still the caller's. */
    private fun begin(prepared: AutoCloseable): Boolean {
        val renderer = tv ?: return false
        val by = way ?: return false
        val what = when (choice) {
            LiveChoice.Window -> LiveWhat.Window(window?.id ?: return false.also { refreshWindows() })
            LiveChoice.Part -> LiveWhat.Part(display ?: return false, area ?: return false)
            LiveChoice.Whole -> LiveWhat.Whole(display ?: return false)
            LiveChoice.SecondScreen -> LiveWhat.SecondScreen(1920, 1080)
        }
        val mine = ++turn
        phase = LivePhase.Starting
        lost = false
        if (choice == LiveChoice.Part) showFrame()
        val wait = makeWay() // never a cast and a showing at once
        val before = closing
        val lock = runCatching { screens.keepAwake() }.getOrNull()
        awake = AutoCloseable { prepared.close(); lock?.close() }
        val enteredCode = code
        val currentPairer = activePairer
        val needPair = by == LiveWay.Quick && currentPairer != null && !paired
        scope.launch {
            val (resolvedPairing, failReason) = withContext(Dispatchers.IO) {
                try {
                    before?.awaitClosed(WAIT_MS)
                    wait(renderer)
                    if (by != LiveWay.Quick) null to null
                    else if (currentPairer != null) {
                        if (needPair) {
                            when (val res = currentPairer.pair(renderer, enteredCode, screens.deviceName())) {
                                is PairAttempt.Paired -> res.pairing to null
                                PairAttempt.WrongCode -> null to LiveResult.WrongCode
                                PairAttempt.NotPairing -> null to LiveResult.NotPairing
                                PairAttempt.TooManyTries -> null to LiveResult.TooManyTries
                                PairAttempt.NoConnection -> null to LiveResult.NoConnection
                                PairAttempt.Failed -> null to LiveResult.Failed
                            }
                        } else {
                            runCatching { currentPairer.pairingFor(renderer.id) }.getOrNull() to null
                        }
                    } else {
                        pairing(enteredCode) to null
                    }
                } catch (_: Exception) {
                    null to LiveResult.Failed
                }
            }
            if (mine != turn) return@launch // stopped before pairing finished
            if (failReason != null) return@launch finish(failReason)
            if (by == LiveWay.Quick && resolvedPairing == null) {
                return@launch finish(if (currentPairer != null) LiveResult.WrongCode else LiveResult.Failed)
            }
            if (needPair && currentPairer != null) {
                paired = true
                pairedAuthFailures = 0
            }
            val c = LiveCast(
                renderer, screens.source, what, by, screens.deviceName(), resolvedPairing,
                onLost = { now -> scope.launch { if (mine == turn) lost = now } },
                onEnd = { why -> scope.launch { if (mine == turn) finish(why) } },
                onShown = { scope.launch { if (mine == turn) shown(what) } },
            )
            cast = c
            if (what is LiveWhat.Part) area?.let { c.move(it) }
            onStarted(renderer)
            c.start()
        }
        return true
    }

    private fun shown(what: LiveWhat) {
        phase = LivePhase.Showing
        pairedAuthFailures = 0
        if (what is LiveWhat.Part) area?.let { cast?.move(it) } // moved while the TV was asked
        val o = outline ?: runCatching { screens.outline(what, ::fromOutline) { scope.launch { stop() } } }.getOrNull()
        outline = o
        o?.stopButton(stopLabel)
    }

    /** Ends the showing, or the one that is starting. Also while the interface goes away. */
    fun stop() {
        if (!busy) return
        turn++
        finish(LiveResult.Stopped)
    }

    /** Waits up to [ms] for the last showing to be over at the TV; blocking. */
    fun awaitStopped(ms: Long = WAIT_MS) { closing?.awaitClosed(ms) }

    private fun finish(why: LiveResult) {
        cast?.let { it.close(); closing = it }
        cast = null
        hideOutline()
        awake?.close()
        awake = null
        lost = false
        phase = LivePhase.Choosing
        result = why
        if (why == LiveResult.WrongCode) {
            code = "" // the TV may show a new one
            val currentTv = tv
            val currentPairer = activePairer
            if (paired && currentTv != null && currentPairer != null) {
                // Retry once before dropping a saved pairing on a single WrongCode.
                if (++pairedAuthFailures >= 2) {
                    pairedAuthFailures = 0
                    scope.launch(Dispatchers.IO) { runCatching { currentPairer.forget(currentTv.id) } }
                    paired = false
                    result = LiveResult.PairingForgotten
                } else {
                    result = LiveResult.NotAccepted
                }
            }
        }
        refreshWindows()
    }

    /** For a file that is cast now: the showing ends and the entry closes. */
    fun giveWay() {
        stop()
        leave()
    }

    private fun showFrame() {
        if (outline != null) return
        val what = LiveWhat.Part(display ?: return, area ?: return)
        outline = runCatching { screens.outline(what, ::fromOutline) { scope.launch { stop() } } }.getOrNull()
    }

    private fun fromOutline(to: LiveArea) { scope.launch { if (outline != null) moved(to) } }

    private fun hideOutline() {
        outline?.close()
        outline = null
    }

    companion object {
        const val CODE_DIGITS = 6
        private const val WAIT_MS = 3000L
        /** Smaller than this nothing can be read on a TV. */
        const val LEAST_WIDTH = 160.0
        const val LEAST_HEIGHT = 90.0

        /** When the OS secure store is unavailable, never fall back to DEV code pairing either. */
        internal fun resolveAllowQuick(
            quickAllowed: Boolean?,
            status: PairerStatus,
            devAllowed: Boolean = DevOnlyCodePairing.allowed,
        ): Boolean = quickAllowed ?: (
            (status as? PairerStatus.Ready)?.pairer?.available == true ||
                (devAllowed && status !is PairerStatus.UnavailableNow)
            )

        /** In the middle, in the TV's shape, so that nothing is cut off by black bars. */
        internal fun firstPart(size: LiveSize): LiveArea {
            val w = minOf(size.width * 0.6, size.height * 0.6 * 16 / 9)
            val h = w * 9 / 16
            return LiveArea((size.width - w) / 2, (size.height - h) / 2, w, h).inside(size)
        }

        internal fun LiveArea.inside(size: LiveSize): LiveArea {
            val w = width.coerceIn(minOf(LEAST_WIDTH, size.width), size.width)
            val h = height.coerceIn(minOf(LEAST_HEIGHT, size.height), size.height)
            return LiveArea(x.coerceIn(0.0, size.width - w), y.coerceIn(0.0, size.height - h), w, h)
        }
    }
}
