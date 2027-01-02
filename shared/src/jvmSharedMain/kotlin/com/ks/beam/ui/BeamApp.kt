package com.ks.beam.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.collectAsState
import com.ks.beam.resources.settings_title
import com.ks.utility.appupdate.ui.UpdatePopup
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalDensity
import com.ks.beam.resources.cast_position_of
import com.ks.beam.resources.cast_position
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.CustomAccessibilityAction
import com.ks.beam.resources.cast_volume
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import com.ks.beam.resources.devices_firewall
import com.ks.beam.resources.devices_local_network
import com.ks.beam.resources.cast_firewall
import com.ks.beam.resources.cast_pending
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.Key
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ks.beam.core.AvTransport
import com.ks.beam.core.Renderer
import com.ks.beam.resources.Res
import com.ks.beam.resources.app_name
import com.ks.beam.resources.cast_channel
import com.ks.beam.resources.cast_choose_file
import com.ks.beam.resources.cast_play
import com.ks.beam.resources.cast_seek_back
import com.ks.beam.resources.cast_seek_forward
import com.ks.beam.resources.cast_starting
import com.ks.beam.resources.cast_stop
import com.ks.beam.resources.cast_to
import com.ks.beam.resources.cast_unsupported
import com.ks.beam.resources.common_close
import com.ks.beam.resources.common_pause
import com.ks.beam.resources.devices_choose
import com.ks.beam.resources.devices_empty
import com.ks.beam.resources.devices_refresh
import com.ks.beam.resources.devices_searching
import com.ks.beam.resources.devices_title
import com.ks.beam.resources.error_format
import com.ks.beam.resources.error_no_response
import com.ks.beam.resources.error_refused
import com.ks.beam.resources.error_unreadable
import com.ks.beam.resources.live_show
import com.ks.beam.resources.live_stop
import org.jetbrains.compose.resources.stringResource

private val Accent = Color(0xFF7C5CFF)
private val AccentLight = Color(0xFF5B3FD6)

private val BeamDarkColors = darkColorScheme(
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

private val BeamLightColors = lightColorScheme(
    primary = AccentLight,
    onPrimary = Color.White,
    secondaryContainer = Color(0xFFEAE5FF),
    onSecondaryContainer = Color(0xFF1F164D),
    background = Color(0xFFF7F7FA),
    surface = Color(0xFFF7F7FA),
    surfaceVariant = Color(0xFFECEBF2),
    onSurface = Color(0xFF17161F),
    onSurfaceVariant = Color(0xFF565266),
    outlineVariant = Color(0xFFD5D2E0),
)

/**
 * The sender's interface. Desktop entry points create [state] themselves so the window's menus and
 * keys reach it; [contentPadding] keeps content clear of a macOS title bar drawn over the window.
 */
@Composable
fun BeamApp(
    platform: BeamPlatform,
    state: BeamState = rememberBeamState(platform),
    contentPadding: PaddingValues = PaddingValues(),
) {
    LaunchedEffect(Unit) { state.search() }
    // The cast ends with the interface (window closed, app swiped away), releasing its lock.
    DisposableEffect(state) { onDispose { state.stop(); state.live?.giveWay() } }

    val dark = when (state.themeChoice) {
        ThemeChoice.System -> isSystemInDarkTheme()
        ThemeChoice.Dark -> true
        ThemeChoice.Light -> false
    }
    SideEffect { platform.onAppearanceChanged(dark) }
    val scheme = platform.colorScheme(dark) ?: if (dark) BeamDarkColors else BeamLightColors

    MaterialTheme(colorScheme = scheme) {
        platform.ProvideLanguage(state.language) {
            // The OS's media controls (Android notification) show these, in the chosen language.
            val labels = CastLabels(
                castingTo = stringResource(Res.string.cast_to, (state.cast?.renderer ?: state.selected)?.name.orEmpty()),
                play = stringResource(Res.string.cast_play),
                pause = stringResource(Res.string.common_pause),
                back = stringResource(Res.string.cast_seek_back),
                forward = stringResource(Res.string.cast_seek_forward),
                stop = stringResource(Res.string.cast_stop),
                channel = stringResource(Res.string.cast_channel),
            )
            val stopShowing = stringResource(Res.string.live_stop)
            val showing = stringResource(Res.string.live_show)
            val appName = stringResource(Res.string.app_name)
            SideEffect { state.labels = labels; state.live?.label(showing, stopShowing) }
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                BoxWithConstraints(
                    Modifier.fillMaxSize().safeDrawingPadding().padding(contentPadding),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    val cast = state.cast
                    val live = state.live?.takeIf { it.tv != null }
                    // A wide window (a desktop, a tablet) keeps the TVs beside the cast controls.
                    val twoPanes = maxWidth >= 840.dp && cast != null && !state.settingsOpen
                    Column(Modifier.widthIn(max = if (twoPanes) 1200.dp else 720.dp).fillMaxSize().padding(20.dp)) {
                        if (state.settingsOpen) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                                SettingsScreen(
                                    appVersion = platform.appVersion,
                                    languageChoice = state.languageChoice,
                                    onLanguage = state::chooseLanguage,
                                    themeChoice = state.themeChoice,
                                    onTheme = state::chooseTheme,
                                    updates = platform.updater,
                                    ledger = platform.ledger,
                                    onBack = { state.settingsOpen = false },
                                )
                            }
                        } else {
                            Header(state)
                            Spacer(Modifier.height(16.dp))
                            state.error?.let { ErrorBanner(it) { state.error = null } }
                            if (live != null) {
                                LivePanel(live)
                            } else if (twoPanes && cast != null) {
                                Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(32.dp)) {
                                    Column(Modifier.weight(1f)) { DevicePanel(state) }
                                    Column(Modifier.weight(1f)) { CastPanel(state, cast.renderer, cast.media.name) }
                                }
                            } else if (cast != null) {
                                CastPanel(state, cast.renderer, cast.media.name)
                            } else {
                                DevicePanel(state)
                            }
                        }
                    }
                }
                platform.updater?.let { UpdatePopup(it, appName) }
            }
        }
    }
}

/** The interface's state, kept for as long as the composition. */
@Composable
fun rememberBeamState(platform: BeamPlatform): BeamState {
    val scope = rememberCoroutineScope()
    return remember { BeamState(platform, scope) }
}

/**
 * The keys every sender shares, matching the TV remote ([Constraints](specs/constraints.md)):
 * Space plays or pauses, left and right seek 10 s, up and down change the TV's volume, Esc stops.
 * Only while casting.
 */
fun BeamState.handleKey(event: KeyEvent): Boolean {
    if (event.type != KeyEventType.KeyDown) return false
    if (event.isCtrlPressed || event.isMetaPressed || event.isAltPressed) return false
    if (settingsOpen && event.key == Key.Escape) { settingsOpen = false; return true }
    if (live?.busy == true && event.key == Key.Escape) { live.stop(); return true }
    if (cast == null || live?.tv != null) return false // in "Show on the TV" the arrows move the frame
    when (event.key) {
        Key.Spacebar -> togglePlay()
        Key.DirectionLeft -> seekBy(-10)
        Key.DirectionRight -> seekBy(10)
        Key.DirectionUp -> if (volume != null) changeVolume(VOLUME_STEP) else return false
        Key.DirectionDown -> if (volume != null) changeVolume(-VOLUME_STEP) else return false
        Key.Escape -> stop()
        else -> return false
    }
    return true
}

@Composable
private fun Header(state: BeamState) {
    val updateNews = state.platform.updater?.state?.collectAsState()?.value?.news
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(
            BeamIcons.Cast,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(26.dp),
        )
        Text(
            stringResource(Res.string.app_name),
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Box(contentAlignment = Alignment.CenterEnd) {
            FocusableTextButton(
                text = stringResource(Res.string.settings_title),
                icon = BeamIcons.Settings,
                onClick = { state.settingsOpen = true },
            )
            if (updateNews != null) {
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 10.dp, end = 6.dp)
                        .size(8.dp)
                        .background(MaterialTheme.colorScheme.primary, CircleShape),
                )
            }
        }
    }
}

@Composable
private fun ColumnScope.DevicePanel(state: BeamState) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(Res.string.devices_title), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
        if (state.searching) {
            val searchingLabel = stringResource(Res.string.devices_searching)
            CircularProgressIndicator(Modifier.size(18.dp).semantics { contentDescription = searchingLabel }, strokeWidth = 2.dp)
        } else {
            TextButton(onClick = state::search, modifier = Modifier.heightIn(min = 48.dp)) {
                Icon(BeamIcons.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.size(6.dp))
                Text(stringResource(Res.string.devices_refresh))
            }
        }
    }
    Spacer(Modifier.height(8.dp))
    val message = when {
        state.renderers.isNotEmpty() -> null
        state.searching && !state.nothingFound -> stringResource(Res.string.devices_searching)
        else -> stringResource(Res.string.devices_empty)
    }
    if (message != null) {
        Text(message, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 12.dp))
        val help = when (state.networkHelp) {
            NetworkHelp.None -> null
            NetworkHelp.MacLocalNetwork -> Res.string.devices_local_network
            NetworkHelp.WindowsFirewall -> Res.string.devices_firewall
        }
        if (state.nothingFound && help != null) {
            Text(stringResource(help), color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(bottom = 12.dp))
        }
    }
    LazyColumn(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(state.renderers, key = { it.id }) { r -> DeviceRow(r, r.id == state.selected?.id) { state.selected = r } }
    }
    Spacer(Modifier.height(16.dp))
    val waiting = state.pendingMedia
    if (waiting != null) {
        Text(
            stringResource(Res.string.cast_pending, waiting.name), color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        Spacer(Modifier.height(8.dp))
    } else if (state.renderers.isNotEmpty() && state.selected == null) {
        Text(stringResource(Res.string.devices_choose), color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(8.dp))
    }
    Button(
        onClick = state::chooseFileAndCast,
        enabled = state.selected != null && !state.starting,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth().height(52.dp),
    ) {
        if (state.starting) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Color.White)
            Spacer(Modifier.size(10.dp))
            Text(stringResource(Res.string.cast_starting), fontWeight = FontWeight.SemiBold)
        } else {
            Icon(BeamIcons.Cast, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.size(8.dp))
            Text(stringResource(Res.string.cast_choose_file), fontWeight = FontWeight.SemiBold)
        }
    }
    state.live?.let { live ->
        Spacer(Modifier.height(10.dp))
        FilledTonalButton(
            onClick = { state.selected?.let(live::open) },
            enabled = state.selected != null && !state.starting,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth().height(52.dp),
        ) {
            Icon(BeamIcons.ScreenShare, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.size(8.dp))
            Text(stringResource(Res.string.live_show), fontWeight = FontWeight.Medium)
        }
    }
}

@Composable
private fun DeviceRow(r: Renderer, selected: Boolean, onClick: () -> Unit) {
    val isSpeaker = r.model.contains("speaker", ignoreCase = true) ||
        r.name.contains("speaker", ignoreCase = true) ||
        r.model.contains("soundbar", ignoreCase = true)
    Card(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant,
        ),
        border = if (selected) BorderStroke(2.dp, Accent) else null,
        // Screen readers say which TV is chosen.
        modifier = Modifier.fillMaxWidth().semantics { this.selected = selected },
    ) {
        Row(
            Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                if (isSpeaker) BeamIcons.Speaker else BeamIcons.Tv,
                contentDescription = null,
                tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(22.dp),
            )
            Column(Modifier.weight(1f)) {
                Text(r.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val detail = listOf(r.manufacturer, r.model).filter { it.isNotBlank() }.joinToString(" · ")
                if (detail.isNotEmpty()) {
                    Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.CastPanel(state: BeamState, renderer: Renderer, fileName: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(
            BeamIcons.CastConnected,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(18.dp),
        )
        Text(stringResource(Res.string.cast_to, renderer.name), color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    Spacer(Modifier.height(6.dp))
    Text(fileName, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
    if (state.tvCannotRead && state.networkHelp == NetworkHelp.WindowsFirewall) {
        Spacer(Modifier.height(12.dp))
        Text(
            stringResource(Res.string.cast_firewall), color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
    Spacer(Modifier.height(24.dp))

    val duration = state.position.durationSeconds
    var dragging by remember { mutableStateOf<Float?>(null) }
    // Screen readers: "Position in the file, 0:12:30 of 1:42:00", with back and forward 10 s as actions.
    val positionLabel = stringResource(Res.string.cast_position)
    val positionText = stringResource(
        Res.string.cast_position_of,
        AvTransport.formatTime(dragging?.toLong() ?: state.position.seconds),
        AvTransport.formatTime(duration),
    )
    val backLabel = stringResource(Res.string.cast_seek_back)
    val forwardLabel = stringResource(Res.string.cast_seek_forward)
    Slider(
        value = dragging ?: state.position.seconds.toFloat(),
        onValueChange = { dragging = it },
        onValueChangeFinished = { dragging?.let { state.seekTo(it.toLong()) }; dragging = null },
        valueRange = 0f..duration.coerceAtLeast(1).toFloat(),
        enabled = duration > 0,
        modifier = Modifier.semantics {
            contentDescription = positionLabel
            stateDescription = positionText
            customActions = listOf(
                CustomAccessibilityAction(backLabel) { state.seekBy(-10); true },
                CustomAccessibilityAction(forwardLabel) { state.seekBy(10); true },
            )
        },
    )
    Row {
        Text(AvTransport.formatTime(dragging?.toLong() ?: state.position.seconds), style = MaterialTheme.typography.bodySmall)
        Spacer(Modifier.weight(1f))
        if (duration > 0) Text(AvTransport.formatTime(duration), style = MaterialTheme.typography.bodySmall)
    }
    Spacer(Modifier.height(20.dp))
    val playPause: @Composable (Modifier) -> Unit = { m ->
        Button(onClick = state::togglePlay, modifier = m.heightIn(min = 48.dp)) {
            Icon(
                if (state.playing) BeamIcons.Pause else BeamIcons.Play,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.size(6.dp))
            Text(stringResource(if (state.playing) Res.string.common_pause else Res.string.cast_play))
        }
    }
    // Large text (the system's font size, 130% and up): play/pause gets its own row, so no word has to
    // break in a third of the width.
    val largeText = LocalDensity.current.fontScale >= 1.3f
    if (largeText) {
        playPause(Modifier.fillMaxWidth())
        Spacer(Modifier.height(12.dp))
    }
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
        FilledTonalButton(onClick = { state.seekBy(-10) }, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
            Icon(BeamIcons.Replay10, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.size(6.dp))
            Text(stringResource(Res.string.cast_seek_back))
        }
        if (!largeText) playPause(Modifier.weight(1f))
        FilledTonalButton(onClick = { state.seekBy(10) }, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
            Icon(BeamIcons.Forward10, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.size(6.dp))
            Text(stringResource(Res.string.cast_seek_forward))
        }
    }
    state.volume?.let { level ->
        // The TV's own volume (RenderingControl), when it has one.
        Spacer(Modifier.height(20.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(
                BeamIcons.VolumeUp,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
            Text(stringResource(Res.string.cast_volume), style = MaterialTheme.typography.bodySmall)
        }
        var dragging by remember { mutableStateOf<Float?>(null) }
        val volumeLabel = stringResource(Res.string.cast_volume)
        Slider(
            value = dragging ?: level.toFloat(),
            onValueChange = { dragging = it },
            onValueChangeFinished = { dragging?.let { state.setVolume(it.toInt()) }; dragging = null },
            valueRange = 0f..100f,
            modifier = Modifier.semantics {
                contentDescription = volumeLabel
                stateDescription = "${(dragging ?: level.toFloat()).toInt()}%"
            },
        )
    }
    Spacer(Modifier.height(12.dp))
    OutlinedButton(onClick = state::stop, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Icon(BeamIcons.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.size(8.dp))
        Text(stringResource(Res.string.cast_stop))
    }
}

@Composable
private fun ErrorBanner(error: BeamError, onClose: () -> Unit) {
    val text = when (error) {
        BeamError.Unsupported -> stringResource(Res.string.cast_unsupported)
        BeamError.Unreadable -> stringResource(Res.string.error_unreadable)
        BeamError.NoResponse -> stringResource(Res.string.error_no_response)
        is BeamError.Format -> stringResource(Res.string.error_format, error.code)
        is BeamError.Refused -> stringResource(Res.string.error_refused, error.code)
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = Color(0xFF3A1D24)),
        // Read out as soon as it appears.
        modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp).clickable(onClick = onClose)
            .semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Row(Modifier.padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(text, modifier = Modifier.weight(1f).padding(vertical = 8.dp))
            TextButton(onClick = onClose, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(Res.string.common_close)) }
        }
    }
}

/** The volume step for keys and the phone's volume buttons. */
const val VOLUME_STEP = 5
