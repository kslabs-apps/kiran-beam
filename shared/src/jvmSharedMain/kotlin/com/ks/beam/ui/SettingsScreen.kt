package com.ks.beam.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ks.beam.core.ledger.LocalLedger
import com.ks.beam.core.ledger.NoteSubmitResult
import com.ks.beam.resources.Res
import com.ks.beam.resources.app_name
import com.ks.beam.resources.common_back
import com.ks.beam.resources.common_language
import com.ks.beam.resources.common_language_english
import com.ks.beam.resources.common_language_hindi
import com.ks.beam.resources.common_language_system
import com.ks.beam.resources.settings_about
import com.ks.beam.resources.settings_appearance
import com.ks.beam.resources.settings_ledger_fault_hint
import com.ks.beam.resources.settings_ledger_fault_toggle
import com.ks.beam.resources.settings_ledger_kind_bug
import com.ks.beam.resources.settings_ledger_kind_idea
import com.ks.beam.resources.settings_ledger_kind_ux_polish
import com.ks.beam.resources.settings_ledger_note_close
import com.ks.beam.resources.settings_ledger_note_empty
import com.ks.beam.resources.settings_ledger_note_failed
import com.ks.beam.resources.settings_ledger_note_hint
import com.ks.beam.resources.settings_ledger_note_label
import com.ks.beam.resources.settings_ledger_note_open
import com.ks.beam.resources.settings_ledger_note_save
import com.ks.beam.resources.settings_ledger_note_saved
import com.ks.beam.resources.settings_ledger_note_secret
import com.ks.beam.resources.settings_ledger_title
import com.ks.beam.resources.settings_theme_dark
import com.ks.beam.resources.settings_theme_light
import com.ks.beam.resources.settings_theme_system
import com.ks.beam.resources.settings_title
import com.ks.beam.resources.settings_version
import com.ks.beam.resources.settings_website
import com.ks.utility.appupdate.ui.AppUpdates
import com.ks.utility.appupdate.ui.UpdatePopup
import com.ks.utility.appupdate.ui.UpdatesSection
import com.ks.utility.journal.LedgerConstants
import com.ks.utility.journal.NoteKind
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/**
 * Calm, native Settings shared across Mac, Windows, Android phone, and Google TV.
 * Flat layout with hairline dividers, constrained reading width, 48 dp minimum touch targets,
 * and visible D-pad focus borders — no nested cards, no gradients, no decorative icon circles.
 */
@Composable
fun SettingsScreen(
    appVersion: String,
    languageChoice: LanguageChoice,
    onLanguage: (LanguageChoice) -> Unit,
    updates: AppUpdates?,
    onBack: () -> Unit,
    themeChoice: ThemeChoice? = null,
    onTheme: ((ThemeChoice) -> Unit)? = null,
    ledger: LocalLedger? = null,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier
            .widthIn(max = 560.dp)
            .fillMaxWidth()
            .verticalScroll(rememberScrollState()),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(Res.string.settings_title),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f).semantics { heading() },
            )
            FocusableTextButton(stringResource(Res.string.common_back), onClick = onBack)
        }

        if (themeChoice != null && onTheme != null) {
            SectionHeading(stringResource(Res.string.settings_appearance))
            Column(Modifier.selectableGroup()) {
                OptionRow(stringResource(Res.string.settings_theme_system), themeChoice == ThemeChoice.System) { onTheme(ThemeChoice.System) }
                OptionRow(stringResource(Res.string.settings_theme_dark), themeChoice == ThemeChoice.Dark) { onTheme(ThemeChoice.Dark) }
                OptionRow(stringResource(Res.string.settings_theme_light), themeChoice == ThemeChoice.Light) { onTheme(ThemeChoice.Light) }
            }
            SectionDivider()
        }

        SectionHeading(stringResource(Res.string.common_language))
        Column(Modifier.selectableGroup()) {
            OptionRow(stringResource(Res.string.common_language_system), languageChoice == LanguageChoice.System) { onLanguage(LanguageChoice.System) }
            OptionRow(stringResource(Res.string.common_language_english), languageChoice == LanguageChoice.English) { onLanguage(LanguageChoice.English) }
            OptionRow(stringResource(Res.string.common_language_hindi), languageChoice == LanguageChoice.Hindi) { onLanguage(LanguageChoice.Hindi) }
        }

        if (updates != null) {
            SectionDivider()
            UpdatesSection(updates)
        }

        if (ledger != null) {
            SectionDivider()
            LedgerSection(ledger)
        }

        SectionDivider()
        SectionHeading(stringResource(Res.string.settings_about))
        Column(
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                stringResource(Res.string.app_name),
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
            )
            Text(
                stringResource(Res.string.settings_version, appVersion),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                stringResource(Res.string.settings_website),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun SectionHeading(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(bottom = 6.dp).semantics { heading() },
    )
}

@Composable
private fun SectionDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(vertical = 18.dp),
        thickness = 1.dp,
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
    )
}

@Composable
private fun OptionRow(label: String, selected: Boolean, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = Color.Transparent,
        border = BorderStroke(2.dp, if (focused) colors.onSurface else Color.Transparent),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(8.dp))
            .selectable(
                selected = selected,
                role = Role.RadioButton,
                interactionSource = source,
                indication = androidx.compose.foundation.LocalIndication.current,
                onClick = onClick,
            ),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            RadioButton(selected = selected, onClick = null)
            Text(
                label,
                style = MaterialTheme.typography.bodyLarge,
                color = colors.onSurface,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
fun FocusableTextButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null,
) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    TextButton(
        onClick = onClick,
        interactionSource = source,
        shape = RoundedCornerShape(8.dp),
        border = if (focused) BorderStroke(2.dp, MaterialTheme.colorScheme.onSurface) else null,
        modifier = modifier.heightIn(min = 48.dp),
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.size(6.dp))
        }
        Text(text, maxLines = 1)
    }
}

/** Shows the update pop-up only while the receiver is idle (never over a cast or live screen share). */
@Composable
fun ReceiverUpdatePopup(showing: Boolean, live: Boolean, updates: AppUpdates?, appName: String) {
    if (!showing && !live) {
        updates?.let { UpdatePopup(it, appName) }
    }
}

@Composable
private fun LedgerSection(ledger: LocalLedger) {
    var faultEnabled by remember(ledger) { mutableStateOf(ledger.faultJournalEnabled) }
    var noteFormOpen by remember { mutableStateOf(false) }
    var noteKind by remember { mutableStateOf(NoteKind.Bug) }
    var noteText by remember { mutableStateOf("") }
    var noteFeedback by remember { mutableStateOf<NoteSubmitResult?>(null) }

    SectionHeading(stringResource(Res.string.settings_ledger_title))
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ToggleRow(
            label = stringResource(Res.string.settings_ledger_fault_toggle),
            checked = faultEnabled,
            onCheckedChange = { enabled ->
                faultEnabled = enabled
                ledger.faultJournalEnabled = enabled
            },
        )
        Text(
            stringResource(Res.string.settings_ledger_fault_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 8.dp),
        )
        FocusableTextButton(
            text = stringResource(
                if (noteFormOpen) Res.string.settings_ledger_note_close else Res.string.settings_ledger_note_open,
            ),
            onClick = {
                noteFormOpen = !noteFormOpen
                noteFeedback = null
            },
        )
        if (noteFormOpen) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                FlowRow(
                    modifier = Modifier.selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    KindChip(
                        label = stringResource(Res.string.settings_ledger_kind_bug),
                        selected = noteKind == NoteKind.Bug,
                        onClick = { noteKind = NoteKind.Bug },
                    )
                    KindChip(
                        label = stringResource(Res.string.settings_ledger_kind_ux_polish),
                        selected = noteKind == NoteKind.UxPolish,
                        onClick = { noteKind = NoteKind.UxPolish },
                    )
                    KindChip(
                        label = stringResource(Res.string.settings_ledger_kind_idea),
                        selected = noteKind == NoteKind.Idea,
                        onClick = { noteKind = NoteKind.Idea },
                    )
                }
                OutlinedTextField(
                    value = noteText,
                    onValueChange = { next ->
                        noteText = next.take(LedgerConstants.MAX_NOTE_TEXT_LEN)
                        if (noteFeedback != null) noteFeedback = null
                    },
                    label = { Text(stringResource(Res.string.settings_ledger_note_label)) },
                    supportingText = { Text(stringResource(Res.string.settings_ledger_note_hint)) },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    val saveSource = remember { MutableInteractionSource() }
                    val saveFocused by saveSource.collectIsFocusedAsState()
                    Button(
                        onClick = {
                            val result = ledger.addUserNote(noteKind, noteText, screenId = "settings")
                            noteFeedback = result
                            if (result is NoteSubmitResult.Saved) noteText = ""
                        },
                        interactionSource = saveSource,
                        shape = RoundedCornerShape(8.dp),
                        border = if (saveFocused) BorderStroke(2.dp, MaterialTheme.colorScheme.onSurface) else null,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(stringResource(Res.string.settings_ledger_note_save))
                    }
                    when (noteFeedback) {
                        is NoteSubmitResult.Saved -> Text(
                            stringResource(Res.string.settings_ledger_note_saved),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        NoteSubmitResult.Empty -> Text(
                            stringResource(Res.string.settings_ledger_note_empty),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        NoteSubmitResult.RejectedSecret -> Text(
                            stringResource(Res.string.settings_ledger_note_secret),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        is NoteSubmitResult.Failed -> Text(
                            stringResource(Res.string.settings_ledger_note_failed),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        null -> Unit
                    }
                }
            }
        }
    }
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = Color.Transparent,
        border = BorderStroke(2.dp, if (focused) colors.onSurface else Color.Transparent),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(8.dp))
            .toggleable(
                value = checked,
                role = Role.Switch,
                interactionSource = source,
                indication = androidx.compose.foundation.LocalIndication.current,
                onValueChange = onCheckedChange,
            ),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                label,
                style = MaterialTheme.typography.bodyLarge,
                color = colors.onSurface,
                modifier = Modifier.weight(1f),
            )
            Switch(checked = checked, onCheckedChange = null)
        }
    }
}

@Composable
private fun KindChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val colors = MaterialTheme.colorScheme
    val borderColor = when {
        focused -> colors.onSurface
        selected -> colors.primary
        else -> colors.outlineVariant
    }
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = if (selected) colors.secondaryContainer else Color.Transparent,
        border = BorderStroke(if (focused || selected) 2.dp else 1.dp, borderColor),
        modifier = Modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(8.dp))
            .selectable(
                selected = selected,
                role = Role.RadioButton,
                interactionSource = source,
                indication = androidx.compose.foundation.LocalIndication.current,
                onClick = onClick,
            ),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                label,
                style = MaterialTheme.typography.bodyMedium,
                color = if (selected) colors.onSecondaryContainer else colors.onSurface,
                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
            )
        }
    }
}
