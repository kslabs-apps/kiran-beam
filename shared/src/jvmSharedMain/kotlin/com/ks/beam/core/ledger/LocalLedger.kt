package com.ks.beam.core.ledger

import com.ks.beam.ui.SettingsStore
import com.ks.utility.journal.DurationBucket
import com.ks.utility.journal.EventCode
import com.ks.utility.journal.LedgerConstants
import com.ks.utility.journal.LedgerStore
import com.ks.utility.journal.NoteKind
import com.ks.utility.journal.UserNote
import java.nio.file.Path

/** Result of submitting an offline user note to [LocalLedger]. */
sealed interface NoteSubmitResult {
    data class Saved(val note: UserNote) : NoteSubmitResult
    data object Empty : NoteSubmitResult
    data object RejectedSecret : NoteSubmitResult
    data class Failed(val reason: String?) : NoteSubmitResult
}

/**
 * Thread-safe local, zero-network issue ledger for Kiran Beam (Spec 96 §2, D113/D114).
 *
 * Stores two files inside `<appDataDir>/ledger/`:
 * - `fault-journal.jsonl`: typed [EventCode] counters & anonymized duration buckets,
 *   rolling 15-day prune (`MAX_AGE = 15d`, `MAX_BYTES = 5 MiB`), user-toggleable.
 * - `user-notes.jsonl`: 1-tap offline feedback (`Bug` | `UX Polish` | `Idea`), `status: "open"`,
 *   never auto-pruned at 15 days.
 */
class LocalLedger(
    appDataDir: Path,
    private val settings: SettingsStore,
    private val app: String = APP_ID,
    private val version: String = "0.0.0",
    private val platform: String = "unknown",
    private val clockSecs: () -> Long = { System.currentTimeMillis() / 1000L },
) {
    val ledgerDir: Path = appDataDir.resolve(LedgerConstants.LEDGER_DIR_NAME)
    private val lock = Any()

    /** Whether automatic fault-journal recording is enabled. Persisted in [settings]. */
    var faultJournalEnabled: Boolean
        get() = synchronized(lock) { settings.isFaultJournalEnabled() }
        set(value) = synchronized(lock) { settings.setFaultJournalEnabled(value) }

    /** Records a typed fault event if [faultJournalEnabled] is true. */
    fun recordFault(
        code: EventCode,
        count: Int = 1,
        bucket: DurationBucket? = null,
    ): Boolean = synchronized(lock) {
        if (!settings.isFaultJournalEnabled()) return@synchronized false
        val now = clockSecs()
        runCatching {
            val journal = LedgerStore.loadFaultJournal(ledgerDir, now, journalEnabled = true)
            journal.record(now, code, count, bucket)
            LedgerStore.saveFaultJournal(ledgerDir, journal)
            true
        }.getOrDefault(false)
    }

    /** Records a typed fault event with an anonymized duration bucket if enabled. */
    fun recordFaultDuration(
        code: EventCode,
        durationMs: Long,
        count: Int = 1,
    ): Boolean = synchronized(lock) {
        if (!settings.isFaultJournalEnabled()) return@synchronized false
        val now = clockSecs()
        runCatching {
            val journal = LedgerStore.loadFaultJournal(ledgerDir, now, journalEnabled = true)
            journal.recordDuration(now, code, durationMs, count)
            LedgerStore.saveFaultJournal(ledgerDir, journal)
            true
        }.getOrDefault(false)
    }

    /** Prunes expired fault-journal entries (`> 15d` or `> 5 MiB`). Never touches user notes. */
    fun pruneFaults(nowSecs: Long = clockSecs()): Boolean = synchronized(lock) {
        runCatching {
            val journal = LedgerStore.loadFaultJournal(ledgerDir, nowSecs, settings.isFaultJournalEnabled())
            journal.prune(nowSecs)
            LedgerStore.saveFaultJournal(ledgerDir, journal)
            true
        }.getOrDefault(false)
    }

    /** Saves an offline user note (`status: "open"`). Rejects empty text and likely secrets. */
    fun addUserNote(
        kind: NoteKind,
        text: String,
        screenId: String = "settings",
    ): NoteSubmitResult = synchronized(lock) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return@synchronized NoteSubmitResult.Empty
        if (looksLikeSecret(trimmed)) return@synchronized NoteSubmitResult.RejectedSecret
        val now = clockSecs()
        runCatching {
            val notes = LedgerStore.loadUserNotes(ledgerDir)
            val saved = notes.add(
                nowSecs = now,
                kind = kind,
                text = trimmed,
                app = app,
                version = version,
                platform = platform,
                screenId = screenId,
            ) ?: return@synchronized NoteSubmitResult.Empty
            LedgerStore.saveUserNotes(ledgerDir, notes)
            NoteSubmitResult.Saved(saved)
        }.getOrElse { NoteSubmitResult.Failed(it.message) }
    }

    /** Returns all unharvested (`status: "open"`) user notes. */
    fun openNotes(): List<UserNote> = synchronized(lock) {
        runCatching { LedgerStore.loadUserNotes(ledgerDir).openNotes() }.getOrDefault(emptyList())
    }

    /** Returns the count of unharvested (`status: "open"`) user notes. */
    fun openNotesCount(): Int = openNotes().size

    /** Returns all fault entries currently stored within the 15-day window. */
    fun faultEntries(nowSecs: Long = clockSecs()) = synchronized(lock) {
        runCatching {
            LedgerStore.loadFaultJournal(ledgerDir, nowSecs, settings.isFaultJournalEnabled()).entries
        }.getOrDefault(emptyList())
    }

    /** Marks matching open notes as harvested (called by local harvest tooling). */
    fun ackHarvested(ids: Collection<String>, harvestedAtSecs: Long = clockSecs()): Int = synchronized(lock) {
        runCatching {
            val notes = LedgerStore.loadUserNotes(ledgerDir)
            val updated = notes.ackHarvested(ids, harvestedAtSecs)
            if (updated > 0) LedgerStore.saveUserNotes(ledgerDir, notes)
            updated
        }.getOrDefault(0)
    }

    companion object {
        const val APP_ID: String = "kiran-beam"
        internal const val FAULT_JOURNAL_KEY: String = "faultJournalEnabled"

        private val SECRET_PATTERNS = listOf(
            Regex("""-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----"""),
            Regex("""\bBearer\s+[A-Za-z0-9._~+/=-]{12,}""", RegexOption.IGNORE_CASE),
            Regex("""\b(ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{20,}"""),
            Regex("""\bgithub_pat_[A-Za-z0-9_]{20,}"""),
            Regex("""\bsk-[A-Za-z0-9_-]{20,}"""),
            Regex("""\bAIza[0-9A-Za-z_-]{20,}"""),
            Regex("""\bAKIA[0-9A-Z]{16}\b"""),
            Regex("""\beyJ[A-Za-z0-9_-]{8,}\.eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}"""),
            Regex("""\b(password|passwd|pwd|passcode|token|secret|api[_-]?key|access[_-]?key|private[_-]?key)\s*[:=]\s*[^\s,;]{4,}""", RegexOption.IGNORE_CASE),
            Regex("""\b(pin|otp)\s*[:=]\s*\d{4,}""", RegexOption.IGNORE_CASE),
            Regex("""https?://[^/\s:@]+:[^/\s@]+@""", RegexOption.IGNORE_CASE),
        )

        /** Rejects pasted credentials, tokens, private keys, JWTs, or secret key/value pairs. */
        fun looksLikeSecret(raw: String): Boolean {
            if (raw.isBlank()) return false
            return SECRET_PATTERNS.any { it.containsMatchIn(raw) }
        }
    }
}

fun SettingsStore.isFaultJournalEnabled(): Boolean =
    getString(LocalLedger.FAULT_JOURNAL_KEY) != "false"

fun SettingsStore.setFaultJournalEnabled(enabled: Boolean) =
    putString(LocalLedger.FAULT_JOURNAL_KEY, if (enabled) "true" else "false")
