package com.ks.beam.tv

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import android.view.KeyEvent
import android.view.SurfaceView
import androidx.compose.ui.platform.LocalContext
import androidx.media3.ui.DefaultTimeBar
import java.lang.ref.WeakReference
import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.foundation.border
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.ui.PlayerView
import com.ks.beam.resources.Res
import com.ks.beam.resources.app_name
import com.ks.beam.resources.live_code
import com.ks.beam.resources.live_code_pair_hint
import com.ks.beam.resources.live_forget_device
import com.ks.beam.resources.live_forget_failed
import com.ks.beam.resources.live_from
import com.ks.beam.resources.live_lost
import com.ks.beam.resources.live_pair_button
import com.ks.beam.resources.live_pair_new_code
import com.ks.beam.resources.live_paired_device
import com.ks.beam.core.live.PairedPeer
import com.ks.beam.resources.receiver_back_hint
import com.ks.beam.resources.receiver_cant_play
import com.ks.beam.resources.receiver_how_to
import com.ks.beam.resources.receiver_no_network
import com.ks.beam.resources.receiver_over_apps
import com.ks.beam.resources.receiver_over_apps_allow
import com.ks.beam.resources.receiver_ready
import com.ks.beam.resources.settings_title
import com.ks.beam.ui.FocusableTextButton
import com.ks.beam.ui.LanguageChoice
import com.ks.beam.ui.ReceiverUpdatePopup
import com.ks.beam.ui.SettingsScreen
import com.ks.utility.appupdate.ui.AppUpdates
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.stringResource

private val Accent = Color(0xFF7C5CFF)

/**
 * The receiver on the TV: the ready screen, or what a sender cast. D-pad: the language button on
 * the ready screen; Media3's controls during playback; Back stops what is showing.
 */
@Composable
fun ReceiverScreen(
    name: String,
    online: Boolean,
    showing: NowShowing?,
    target: ExoTarget?,
    languageChoice: LanguageChoice,
    onLanguage: (LanguageChoice) -> Unit,
    canShowOverApps: Boolean = true,
    onAllowOverApps: () -> Unit = {},
    updates: AppUpdates? = null,
    appVersion: String = "0.0.0",
    live: LiveView? = null,
    ledger: com.ks.beam.core.ledger.LocalLedger? = null,
) {
    var settingsOpen by remember { mutableStateOf(false) }
    val darkScheme = darkColorScheme(
        primary = Accent,
        onPrimary = Color.White,
        secondaryContainer = Color(0xFF2A2440),
        onSecondaryContainer = Color(0xFFE6E0FF),
        background = Color(0xFF0F0F14),
        surface = Color(0xFF0F0F14),
        surfaceVariant = Color(0xFF1C1B24),
        onSurfaceVariant = Color(0xFFB4B0C6),
        outlineVariant = Color(0xFF322F45),
    )
    MaterialTheme(colorScheme = darkScheme) {
        val appName = stringResource(Res.string.app_name)
        Surface(Modifier.fillMaxSize(), color = Color(0xFF0F0F14), contentColor = Color.White) {
            Box(Modifier.fillMaxSize()) {
                val screen = live?.now
                if (screen != null) {
                    Live(live, screen)
                    BackHandler { live.stop() }
                    return@Box
                }
                if (settingsOpen && showing == null) {
                    Box(Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 32.dp), contentAlignment = Alignment.TopCenter) {
                        SettingsScreen(
                            appVersion = appVersion,
                            languageChoice = languageChoice,
                            onLanguage = onLanguage,
                            updates = updates,
                            ledger = ledger,
                            onBack = { settingsOpen = false },
                        )
                    }
                    BackHandler { settingsOpen = false }
                } else {
                    when (showing) {
                        null -> Ready(
                            name, online, canShowOverApps, onAllowOverApps, updates,
                            onOpenSettings = { settingsOpen = true },
                            liveCode = live?.code,
                            pairedDevices = live?.pairedDevices.orEmpty(),
                            forgetFailed = live?.forgetFailed == true,
                            hasLive = live != null,
                            onShowPin = { live?.showPin() },
                            onForgetDevice = { live?.forgetDevice(it) },
                        )
                        is NowShowing.Media -> if (target != null) Playback(target)
                        is NowShowing.Photo -> Photo(showing.url, showing.title)
                        is NowShowing.CannotPlay -> Message(stringResource(Res.string.receiver_cant_play, showing.title))
                    }
                    if (showing != null) BackHandler { target?.stop() }
                }
                ReceiverUpdatePopup(showing = showing != null, live = screen != null, updates = updates, appName = appName)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Ready(
    name: String,
    online: Boolean,
    canShowOverApps: Boolean,
    onAllowOverApps: () -> Unit,
    updates: AppUpdates?,
    onOpenSettings: () -> Unit,
    liveCode: String?,
    pairedDevices: List<PairedPeer> = emptyList(),
    forgetFailed: Boolean = false,
    hasLive: Boolean = false,
    onShowPin: () -> Unit = {},
    onForgetDevice: (String) -> Unit = {},
) {
    val updateNews = updates?.state?.collectAsState()?.value?.news
    Box(Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = if (hasLive && !canShowOverApps) 24.dp else 32.dp)) {
        val focus = remember { FocusRequester() }
        Box(Modifier.align(Alignment.TopEnd)) {
            FocusableTextButton(
                text = stringResource(Res.string.settings_title),
                onClick = onOpenSettings,
                modifier = Modifier.focusRequester(focus),
            )
            if (updateNews != null) {
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 10.dp, end = 6.dp)
                        .size(8.dp)
                        .background(Accent, CircleShape),
                )
            }
        }
        LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
        Column(
            Modifier.align(Alignment.Center).widthIn(max = 900.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            // Every TV size lays out 960 x 540 dp; keep banner compact when pairing controls
            // or overlay hint are shown so nothing clips in English or Hindi.
            val extraTight = !canShowOverApps && hasLive
            val compact = !canShowOverApps || hasLive
            Image(
                painterResource(R.drawable.tv_banner), contentDescription = null,
                modifier = when {
                    extraTight -> Modifier.size(136.dp, 76.dp)
                    compact -> Modifier.size(180.dp, 101.dp)
                    else -> Modifier.size(280.dp, 158.dp)
                }.clip(RoundedCornerShape(16.dp)),
            )
            Spacer(Modifier.height(if (extraTight) 8.dp else if (compact) 14.dp else 24.dp))
            Text(stringResource(Res.string.receiver_ready), color = Color.White, fontSize = if (extraTight) 32.sp else if (compact) 38.sp else 44.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(if (extraTight) 4.dp else if (compact) 8.dp else 14.dp))
            Text(
                if (online) stringResource(Res.string.receiver_how_to, name) else stringResource(Res.string.receiver_no_network),
                color = Color(0xFFC9C6D6), fontSize = if (extraTight) 17.sp else if (compact) 20.sp else 23.sp, lineHeight = if (extraTight) 23.sp else if (compact) 28.sp else 32.sp, textAlign = TextAlign.Center,
            )
            if (online && hasLive) {
                Spacer(Modifier.height(if (extraTight) 8.dp else 14.dp))
                if (liveCode != null) {
                    val grouped = if (liveCode.length == 6) "${liveCode.substring(0, 3)} ${liveCode.substring(3)}" else liveCode
                    Column(
                        modifier = Modifier
                            .background(Color(0xFF1A1924), RoundedCornerShape(16.dp))
                            .border(1.dp, Color(0xFF322F45), RoundedCornerShape(16.dp))
                            .padding(horizontal = if (extraTight) 24.dp else 28.dp, vertical = if (extraTight) 8.dp else 12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            stringResource(Res.string.live_code, grouped),
                            color = Color.White,
                            fontSize = if (extraTight) 23.sp else 26.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 2.sp,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(Modifier.height(if (extraTight) 2.dp else 4.dp))
                        Text(
                            stringResource(Res.string.live_code_pair_hint),
                            color = Color(0xFFB4B0C6),
                            fontSize = if (extraTight) 14.sp else 15.sp,
                            lineHeight = if (extraTight) 20.sp else 22.sp,
                            textAlign = TextAlign.Center,
                        )
                    }
                } else if (pairedDevices.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .background(Color(0xFF1C1B28), RoundedCornerShape(50))
                            .border(1.dp, Color(0xFF35314C), RoundedCornerShape(50))
                            .padding(horizontal = 18.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(Modifier.size(8.dp).background(Color(0xFF5CE0A0), CircleShape))
                        Text(
                            stringResource(Res.string.live_paired_device, pairedDevices.joinToString(", ") { it.name }),
                            color = Color(0xFFE6E0FF), fontSize = 16.sp, lineHeight = 24.sp, textAlign = TextAlign.Center,
                        )
                    }
                }
                if (forgetFailed) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        stringResource(Res.string.live_forget_failed),
                        color = Color(0xFFFFB4AB),
                        fontSize = 15.sp,
                        lineHeight = 22.sp,
                        textAlign = TextAlign.Center,
                    )
                }
                Spacer(Modifier.height(10.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    var pairFocused by remember { mutableStateOf(false) }
                    FilledTonalButton(
                        onClick = onShowPin,
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = Color(0xFF2A2440),
                            contentColor = Color(0xFFE6E0FF),
                        ),
                        modifier = Modifier.heightIn(min = 48.dp).onFocusChanged { pairFocused = it.isFocused }
                            .border(3.dp, if (pairFocused) Color.White else Color.Transparent, RoundedCornerShape(50)),
                        contentPadding = PaddingValues(horizontal = 24.dp, vertical = 8.dp),
                    ) {
                        Text(stringResource(if (liveCode == null) Res.string.live_pair_button else Res.string.live_pair_new_code), fontSize = 17.sp, lineHeight = 24.sp)
                    }
                    pairedDevices.forEach { peer ->
                        var forgetFocused by remember(peer.id) { mutableStateOf(false) }
                        val forgetLabel = stringResource(Res.string.live_forget_device)
                        val buttonText = if (pairedDevices.size == 1) forgetLabel else "$forgetLabel (${peer.name})"
                        OutlinedButton(
                            onClick = { onForgetDevice(peer.id) },
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFDCD8EB)),
                            modifier = Modifier.heightIn(min = 48.dp).onFocusChanged { forgetFocused = it.isFocused }
                                .border(3.dp, if (forgetFocused) Color.White else Color(0xFF3E3A54), RoundedCornerShape(50)),
                            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
                        ) {
                            Text(buttonText, fontSize = 16.sp, lineHeight = 22.sp, maxLines = 1)
                        }
                    }
                }
            }
            // Without "Display over other apps" a cast cannot come forward while another app is on
            // screen (Android blocks it); a video then waits, paused, until KS Beam is opened.
            if (!canShowOverApps) {
                Spacer(Modifier.height(if (extraTight) 10.dp else 20.dp))
                Text(
                    stringResource(Res.string.receiver_over_apps),
                    color = Color(0xFFC9C6D6), fontSize = if (extraTight) 16.sp else 20.sp, lineHeight = if (extraTight) 22.sp else 28.sp, textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(if (extraTight) 8.dp else 12.dp))
                var focused by remember { mutableStateOf(false) }
                Button(
                    onClick = onAllowOverApps,
                    // A clear focus ring for the remote (Google TV guidelines).
                    modifier = Modifier.heightIn(min = if (extraTight) 48.dp else 56.dp).onFocusChanged { focused = it.isFocused }
                        .border(3.dp, if (focused) Color.White else Color.Transparent, RoundedCornerShape(50)),
                    contentPadding = PaddingValues(horizontal = 28.dp, vertical = if (extraTight) 6.dp else 12.dp),
                ) {
                    // The button style's 20 sp line clips Devanagari at this size.
                    Text(stringResource(Res.string.receiver_over_apps_allow), fontSize = if (extraTight) 17.sp else 20.sp, lineHeight = if (extraTight) 24.sp else 30.sp)
                }
            }
        }
    }
}

/** A live screen as large as fits; who sends it for the first seconds, and when the connection is lost. */
@Composable
private fun Live(view: LiveView, screen: LiveNow) {
    Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
        AndroidView(
            factory = { context -> SurfaceView(context).apply { keepScreenOn = true; holder.addCallback(view.surface) } },
            modifier = Modifier.aspectRatio(screen.width.toFloat() / screen.height),
        )
        var hint by remember(screen.name) { mutableStateOf(true) }
        LaunchedEffect(screen.name) { delay(4000); hint = false }
        if (hint || screen.lost) {
            Column(
                Modifier.align(Alignment.BottomCenter).padding(48.dp).background(Color(0xCC0F0F14), RoundedCornerShape(16.dp)).padding(24.dp, 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    if (screen.lost) stringResource(Res.string.live_lost) else stringResource(Res.string.live_from, screen.name),
                    color = Color.White, fontSize = 24.sp, lineHeight = 36.sp, textAlign = TextAlign.Center,
                )
                Text(stringResource(Res.string.receiver_back_hint), color = Color(0xFFC9C6D6), fontSize = 18.sp, lineHeight = 28.sp)
            }
        }
    }
}

@OptIn(UnstableApi::class) // PlayerView's controller timeout and the time bar's key step
@Composable
private fun Playback(target: ExoTarget) {
    AndroidView(
        factory = { context ->
            PlayerView(context).apply {
                player = target.player
                useController = true
                controllerShowTimeoutMs = 3000
                keepScreenOn = true
                isFocusable = true
                findViewById<DefaultTimeBar>(androidx.media3.ui.R.id.exo_progress)?.setKeyTimeIncrement(SEEK_STEP_MS)
                post { requestFocus() } // once attached, so the remote's keys reach the controls
                RemoteKeys.view = this
            }
        },
        onRelease = { if (RemoteKeys.view === it) RemoteKeys.view = null },
        modifier = Modifier.fillMaxSize(),
    )
}

@Composable
private fun Photo(url: String, title: String) {
    val context = LocalContext.current
    val bitmap by produceState<Bitmap?>(null, url) { value = withContext(Dispatchers.IO) { loadPhoto(url, displaySize(context)) } }
    bitmap?.let {
        Image(it.asImageBitmap(), contentDescription = title, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
    }
    Text(
        stringResource(Res.string.receiver_back_hint),
        color = Color(0x99FFFFFF),
        modifier = Modifier.padding(24.dp),
    )
}

@Composable
private fun Message(text: String) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(text, color = Color.White, fontSize = 28.sp, textAlign = TextAlign.Center)
            Spacer(Modifier.height(12.dp))
            Text(stringResource(Res.string.receiver_back_hint), color = Color(0x99FFFFFF))
        }
    }
}

/** Held this many key repeats (about half a second), the remote seeks in [HELD_STEP_MS] steps. */
private const val HOLD_REPEATS = 3
private const val HELD_STEP_MS = 30_000L

/**
 * The remote during playback, before any view sees the key ([ReceiverActivity.dispatchKeyEvent]):
 * with the controls hidden, left and right seek straight away, 10 s a press and 30 s steps while
 * held. With the controls shown, the D-pad moves between them as usual.
 */
@OptIn(UnstableApi::class) // isControllerFullyVisible
internal object RemoteKeys {
    // Weak, so a player view the system drops without onRelease is never kept alive here.
    private var ref: WeakReference<PlayerView>? = null
    var view: PlayerView?
        get() = ref?.get()
        set(value) { ref = value?.let(::WeakReference) }

    fun handle(event: KeyEvent): Boolean {
        val v = view ?: return false
        val step = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> -1
            KeyEvent.KEYCODE_DPAD_RIGHT -> 1
            else -> return false
        }
        if (v.isControllerFullyVisible) return false
        val p = v.player ?: return false
        if (event.action == KeyEvent.ACTION_DOWN) {
            val by = if (event.repeatCount >= HOLD_REPEATS) HELD_STEP_MS else SEEK_STEP_MS
            p.seekTo((p.currentPosition + step * by).coerceIn(0, p.duration.takeIf { it > 0 } ?: Long.MAX_VALUE))
        }
        return true
    }
}
