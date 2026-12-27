package com.ks.beam.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ks.beam.core.live.LiveArea
import com.ks.beam.core.live.LiveResult
import com.ks.beam.core.live.LiveWay
import com.ks.beam.core.live.LiveWindow
import com.ks.beam.resources.Res
import com.ks.beam.resources.common_back
import com.ks.beam.resources.live_about_app
import com.ks.beam.resources.live_about_part
import com.ks.beam.resources.live_about_second
import com.ks.beam.resources.live_about_whole
import com.ks.beam.resources.live_allow_how
import com.ks.beam.resources.live_app
import com.ks.beam.resources.live_apps_later
import com.ks.beam.resources.live_apps_loading
import com.ks.beam.resources.live_apps_none
import com.ks.beam.resources.live_asking
import com.ks.beam.resources.live_choose_app
import com.ks.beam.resources.live_code_field
import com.ks.beam.resources.live_code_hint
import com.ks.beam.resources.live_continue
import com.ks.beam.resources.live_end_busy
import com.ks.beam.resources.live_end_code
import com.ks.beam.resources.live_end_failed
import com.ks.beam.resources.live_end_forgotten
import com.ks.beam.resources.live_end_lost
import com.ks.beam.resources.live_end_no_connection
import com.ks.beam.resources.live_end_nothing_shared
import com.ks.beam.resources.live_end_not_accepted
import com.ks.beam.resources.live_end_not_pairing
import com.ks.beam.resources.live_end_on_tv
import com.ks.beam.resources.live_end_permission
import com.ks.beam.resources.live_end_stopped
import com.ks.beam.resources.live_end_too_many_tries
import com.ks.beam.resources.live_end_window
import com.ks.beam.resources.live_frame
import com.ks.beam.resources.live_frame_keys
import com.ks.beam.resources.live_frame_show
import com.ks.beam.resources.live_frame_size
import com.ks.beam.resources.live_lost
import com.ks.beam.resources.live_no_video
import com.ks.beam.resources.live_not_now
import com.ks.beam.resources.live_one_app
import com.ks.beam.resources.live_one_app_hint
import com.ks.beam.resources.live_open_settings
import com.ks.beam.resources.live_part
import com.ks.beam.resources.live_part_hint
import com.ks.beam.resources.live_paired_ready
import com.ks.beam.resources.live_phone
import com.ks.beam.resources.live_phone_asks
import com.ks.beam.resources.live_phone_showing
import com.ks.beam.resources.live_retry_store
import com.ks.beam.resources.live_screen
import com.ks.beam.resources.live_screen_number
import com.ks.beam.resources.live_second
import com.ks.beam.resources.live_second_hint
import com.ks.beam.resources.live_second_by_system
import com.ks.beam.resources.live_second_connect
import com.ks.beam.resources.live_second_not_here
import com.ks.beam.resources.live_second_too_late
import com.ks.beam.resources.live_showing
import com.ks.beam.resources.live_start
import com.ks.beam.resources.live_starting
import com.ks.beam.resources.live_stop
import com.ks.beam.resources.live_store_unavailable
import com.ks.beam.resources.live_title
import com.ks.beam.resources.live_watch_only
import com.ks.beam.resources.live_whole
import com.ks.beam.resources.live_whole_hint
import com.ks.beam.resources.live_why
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/** "Show on the TV" for the TV it was opened for: the choices, the permission, and what is shown now. */
@Composable
internal fun ColumnScope.LivePanel(state: LiveState) {
    val tv = state.tv ?: return
    // What to do next stays in view; only what is above it scrolls in a small window.
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
        when (state.phase) {
            LivePhase.Choosing -> Choices(state, tv.name)
            LivePhase.Permission -> {
                Title(stringResource(Res.string.live_title, tv.name), Modifier.padding(bottom = 12.dp))
                Text(stringResource(Res.string.live_why), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
            LivePhase.PermissionAsked -> {
                Title(stringResource(Res.string.live_title, tv.name), Modifier.padding(bottom = 12.dp))
                Text(stringResource(Res.string.live_allow_how), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
            LivePhase.Starting, LivePhase.Showing -> Showing(state, tv.name)
        }
        Spacer(Modifier.height(16.dp))
    }
    Spacer(Modifier.height(8.dp))
    when (state.phase) {
        LivePhase.Choosing -> MainButton(stringResource(if (state.bySystem) Res.string.live_second_connect else Res.string.live_start), state.canStart, state::start)
        LivePhase.Permission -> {
            MainButton(stringResource(Res.string.live_continue), onClick = state::askPermission)
            TextButton(state::leavePermission, Modifier.fillMaxWidth()) { Text(stringResource(Res.string.live_not_now)) }
        }
        LivePhase.PermissionAsked -> {
            MainButton(stringResource(Res.string.live_open_settings), onClick = state::openPermissionSettings)
            TextButton(state::leavePermission, Modifier.fillMaxWidth()) { Text(stringResource(Res.string.common_back)) }
        }
        LivePhase.Starting, LivePhase.Showing -> MainButton(stringResource(Res.string.live_stop), onClick = state::stop)
    }
}

/** The sentence for each way a showing can end. */
internal fun liveSentence(result: LiveResult): StringResource = when (result) {
    LiveResult.Stopped -> Res.string.live_end_stopped
    LiveResult.StoppedOnTv -> Res.string.live_end_on_tv
    LiveResult.WindowClosed -> Res.string.live_end_window
    LiveResult.NoPermission -> Res.string.live_end_permission
    LiveResult.Failed -> Res.string.live_end_failed
    LiveResult.WrongCode -> Res.string.live_end_code
    LiveResult.NotAccepted -> Res.string.live_end_not_accepted
    LiveResult.PairingForgotten -> Res.string.live_end_forgotten
    LiveResult.NotPairing -> Res.string.live_end_not_pairing
    LiveResult.TooManyTries -> Res.string.live_end_too_many_tries
    LiveResult.NothingShared -> Res.string.live_end_nothing_shared
    LiveResult.Busy -> Res.string.live_end_busy
    LiveResult.NoConnection -> Res.string.live_end_no_connection
    LiveResult.NetworkLost -> Res.string.live_end_lost
}

private fun name(choice: LiveChoice) = when (choice) {
    LiveChoice.Window -> Res.string.live_one_app
    LiveChoice.Part -> Res.string.live_part
    LiveChoice.Whole -> Res.string.live_whole
    LiveChoice.SecondScreen -> Res.string.live_second
}

private fun about(choice: LiveChoice) = when (choice) {
    LiveChoice.Window -> Res.string.live_about_app
    LiveChoice.Part -> Res.string.live_about_part
    LiveChoice.Whole -> Res.string.live_about_whole
    LiveChoice.SecondScreen -> Res.string.live_about_second
}

@Composable
private fun ColumnScope.Choices(state: LiveState, tv: String) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(bottom = 12.dp)) {
        Title(stringResource(Res.string.live_title, tv), Modifier.weight(1f))
        TextButton(onClick = state::leave) { Text(stringResource(Res.string.common_back)) }
    }
    state.result?.let { Notice(stringResource(liveSentence(it)), bad = it != LiveResult.Stopped && it != LiveResult.StoppedOnTv) }
    if (state.storeUnavailable) {
        Notice(stringResource(Res.string.live_store_unavailable), bad = true)
        TextButton(onClick = state::retryStore, modifier = Modifier.padding(bottom = 8.dp)) {
            Text(stringResource(Res.string.live_retry_store))
        }
    }
    when (state.way) {
        null -> Quiet(stringResource(Res.string.live_asking))
        LiveWay.None -> return Notice(stringResource(Res.string.live_no_video), bad = true)
        LiveWay.Slow -> Notice(stringResource(Res.string.live_watch_only))
        LiveWay.Quick -> {}
    }
    if (!state.phone) BoxWithConstraints(Modifier.fillMaxWidth().selectableGroup()) {
        val wide = maxWidth >= 440.dp
        val cards = state.choices.map { c -> @Composable { m: Modifier -> ChoiceCard(state, c, m) } }
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (wide) cards.chunked(2).forEach { pair ->
                Row(Modifier.height(IntrinsicSize.Max), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    pair.forEach { it(Modifier.weight(1f).fillMaxHeight()) }
                }
            } else cards.forEach { it(Modifier.fillMaxWidth()) }
        }
    }
    if (!state.phone) Spacer(Modifier.height(16.dp))
    if (state.choice == LiveChoice.Window) Apps(state)
    if (state.displays.size > 1 && (state.choice == LiveChoice.Part || state.choice == LiveChoice.Whole)) Screens(state)
    if (state.choice == LiveChoice.Part) Frame(state)
    Text(
        stringResource(if (state.phone) Res.string.live_phone_asks else if (state.bySystem) Res.string.live_second_by_system else about(state.choice)),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (state.way == LiveWay.Quick && !state.bySystem && state.paired) {
        Spacer(Modifier.height(14.dp))
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = MaterialTheme.colorScheme.secondaryContainer,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(Modifier.size(8.dp).background(Color(0xFF4CD693), CircleShape))
                Text(
                    stringResource(Res.string.live_paired_ready, tv),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
        }
    }
    if (state.needsCode) {
        Spacer(Modifier.height(16.dp))
        OutlinedTextField(
            value = state.code, onValueChange = state::typeCode, singleLine = true,
            shape = CardShape,
            label = { Text(stringResource(Res.string.live_code_field)) },
            supportingText = { Text(stringResource(Res.string.live_code_hint)) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth().onKeyEvent {
                (it.key == Key.Enter || it.key == Key.NumPadEnter) && it.type == KeyEventType.KeyDown && state.canStart.also { can -> if (can) state.start() }
            },
        )
    }
}

@Composable
private fun ChoiceCard(state: LiveState, choice: LiveChoice, modifier: Modifier) {
    val offered = choice != LiveChoice.SecondScreen || state.second == SecondScreen.Offered || state.second == SecondScreen.BySystem
    val chosen = state.choice == choice
    val hint = when (choice) {
        LiveChoice.Window -> Res.string.live_one_app_hint
        LiveChoice.Part -> Res.string.live_part_hint
        LiveChoice.Whole -> Res.string.live_whole_hint
        LiveChoice.SecondScreen -> when {
            state.way == null || offered -> Res.string.live_second_hint
            state.second == SecondScreen.TooLate -> Res.string.live_second_too_late
            else -> Res.string.live_second_not_here
        }
    }
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = CardShape,
        color = if (chosen) colors.secondaryContainer else if (offered) colors.surfaceVariant else colors.surface,
        contentColor = if (chosen) colors.onSecondaryContainer else colors.onSurfaceVariant,
        border = when {
            focused -> BorderStroke(3.dp, colors.onSurface)
            chosen -> BorderStroke(2.dp, colors.primary)
            !offered -> BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.6f))
            else -> BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.5f))
        },
        modifier = modifier.clip(CardShape).selectable(
            selected = chosen, enabled = offered, role = Role.RadioButton, interactionSource = source,
            indication = androidx.compose.foundation.LocalIndication.current, onClick = { state.choose(choice) },
        ),
    ) {
        Column(Modifier.padding(16.dp)) {
            Text(
                stringResource(name(choice)),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(6.dp))
            Text(stringResource(hint), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun Apps(state: LiveState) {
    val windows = state.windows
    when {
        state.permitted == false -> return Quiet(stringResource(Res.string.live_apps_later))
        windows == null -> return Quiet(stringResource(Res.string.live_apps_loading))
    }
    if (windows!!.isEmpty()) Quiet(stringResource(Res.string.live_apps_none))
    Picker(
        label = stringResource(Res.string.live_app),
        shown = state.window?.let(::title) ?: stringResource(Res.string.live_choose_app),
        items = windows, text = { title(it) }, onOpen = state::refreshWindows, onChoose = { state.window = it },
    )
}

/** "Notes: Shopping"; the app alone when its window has no title or the same one. */
private fun title(w: LiveWindow) = if (w.title.isBlank() || w.title == w.app) w.app else "${w.app}: ${w.title}"

@Composable
private fun Screens(state: LiveState) {
    val names = state.displays.mapIndexed { i, id -> id to stringResource(Res.string.live_screen_number, i + 1) }.toMap()
    Picker(
        label = stringResource(Res.string.live_screen), shown = names[state.display].orEmpty(),
        items = state.displays, text = { names[it].orEmpty() }, onChoose = state::chooseDisplay,
    )
}

@Composable
private fun <T> Picker(label: String, shown: String, items: List<T>, text: (T) -> String, onOpen: () -> Unit = {}, onChoose: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Text(label, style = MaterialTheme.typography.titleSmall)
    Spacer(Modifier.height(6.dp))
    Box {
        OutlinedButton(
            onClick = { onOpen(); open = true },
            shape = CardShape,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics(mergeDescendants = true) { contentDescription = label },
        ) {
            Text(shown, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("▾", Modifier.padding(start = 8.dp).semantics { contentDescription = "" })
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            items.forEach { item ->
                DropdownMenuItem(
                    text = { Text(text(item), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    onClick = { onChoose(item); open = false },
                )
            }
        }
    }
    Spacer(Modifier.height(16.dp))
}

/** Where the orange frame is, and the keyboard's way to move it. */
@Composable
private fun Frame(state: LiveState) {
    val area = state.area ?: return
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val colors = MaterialTheme.colorScheme
    val name = stringResource(Res.string.live_frame)
    val place = place(area)
    Surface(
        shape = CardShape, color = colors.surface, contentColor = colors.onSurface,
        border = if (focused) BorderStroke(3.dp, colors.onSurface) else BorderStroke(1.dp, colors.outline),
        modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) { contentDescription = name; stateDescription = place }
            .onKeyEvent { frameKey(it, state) }.focusable(interactionSource = source),
    ) {
        Column(Modifier.padding(16.dp)) {
            Text("$name: $place", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(4.dp))
            Text(stringResource(Res.string.live_frame_keys), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
    }
    if (!state.frameShown && !state.busy) TextButton(onClick = { state.choose(LiveChoice.Part) }) { Text(stringResource(Res.string.live_frame_show)) }
    Spacer(Modifier.height(16.dp))
}

@Composable
private fun place(a: LiveArea) =
    stringResource(Res.string.live_frame_size, a.width.toInt(), a.height.toInt(), a.x.toInt(), a.y.toInt())

/** Arrow keys move the frame, with Shift they change its size. */
internal fun frameKey(event: KeyEvent, state: LiveState): Boolean {
    if (event.type != KeyEventType.KeyDown || event.isCtrlPressed || event.isMetaPressed || event.isAltPressed) return false
    val (x, y) = when (event.key) {
        Key.DirectionLeft -> -STEP to 0.0
        Key.DirectionRight -> STEP to 0.0
        Key.DirectionUp -> 0.0 to -STEP
        Key.DirectionDown -> 0.0 to STEP
        else -> return false
    }
    if (event.isShiftPressed) state.nudge(dw = x, dh = y) else state.nudge(dx = x, dy = y)
    return true
}

private const val STEP = 20.0

@Composable
private fun ColumnScope.Showing(state: LiveState, tv: String) {
    val starting = state.phase == LivePhase.Starting
    Surface(
        shape = RoundedCornerShape(50),
        color = if (starting) MaterialTheme.colorScheme.surfaceVariant else MaterialTheme.colorScheme.secondaryContainer,
        border = BorderStroke(1.dp, if (starting) MaterialTheme.colorScheme.outlineVariant else MaterialTheme.colorScheme.primary.copy(alpha = 0.4f)),
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Row(
            Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (starting) {
                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
            } else {
                Box(Modifier.size(8.dp).background(Color(0xFF4CD693), CircleShape))
            }
            Text(
                stringResource(if (starting) Res.string.live_starting else Res.string.live_showing, tv),
                style = MaterialTheme.typography.labelLarge,
                color = if (starting) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSecondaryContainer,
            )
        }
    }
    Spacer(Modifier.height(14.dp))
    Surface(
        shape = CardShape,
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(18.dp)) {
            Title(
                state.window?.takeIf { state.choice == LiveChoice.Window }?.let(::title)
                    ?: stringResource(if (state.phone) Res.string.live_phone else name(state.choice)),
                Modifier.padding(bottom = 8.dp),
            )
            Text(
                stringResource(if (state.phone) Res.string.live_phone_showing else about(state.choice)),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    Spacer(Modifier.height(14.dp))
    if (state.lost) Notice(stringResource(Res.string.live_lost), bad = true)
    if (state.way == LiveWay.Slow) Notice(stringResource(Res.string.live_watch_only))
    if (state.choice == LiveChoice.Part) Frame(state)
}

@Composable
private fun Title(text: String, modifier: Modifier) {
    Text(
        text, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis,
        modifier = modifier.semantics { heading() },
    )
}

@Composable
private fun Quiet(text: String) {
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(bottom = 16.dp))
}

/** Read out as soon as it appears. */
@Composable
private fun Notice(text: String, bad: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = CardShape,
        color = if (bad) colors.errorContainer else colors.secondaryContainer,
        contentColor = if (bad) colors.onErrorContainer else colors.onSecondaryContainer,
        modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp).semantics { liveRegion = LiveRegionMode.Polite },
    ) { Text(text, Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) }
}

@Composable
private fun MainButton(text: String, enabled: Boolean = true, onClick: () -> Unit) {
    Button(onClick, Modifier.fillMaxWidth().heightIn(min = 52.dp), shape = CardShape, enabled = enabled) {
        Text(text, fontWeight = FontWeight.SemiBold)
    }
}

private val CardShape = RoundedCornerShape(12.dp)
