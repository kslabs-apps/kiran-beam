package com.ks.beam.core.ledger

import com.ks.beam.ui.SettingsStore
import com.ks.utility.journal.DurationBucket
import com.ks.utility.journal.EventCode
import com.ks.utility.journal.LedgerConstants
import com.ks.utility.journal.NoteKind
import com.ks.utility.journal.NoteStatus
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class LocalLedgerTest {
    private class MemorySettings : SettingsStore {
        private val map = mutableMapOf<String, String>()
        override fun getString(key: String): String? = map[key]
        override fun putString(key: String, value: String) { map[key] = value }
        override fun remove(key: String) { map.remove(key) }
    }

    private fun withTempDir(block: (Path) -> Unit) {
        val dir = Files.createTempDirectory("beam-ledger-test-")
        try {
            block(dir)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun appendsFaultsAndUserNotesToLedgerFiles() = withTempDir { dir ->
        val now = 1_800_000_000L
        val settings = MemorySettings()
        val ledger = LocalLedger(
            appDataDir = dir,
            settings = settings,
            version = "1.9.1",
            platform = "macos",
            clockSecs = { now },
        )

        assertTrue(ledger.recordFault(EventCode.DecodeFallback, count = 2))
        assertTrue(ledger.recordFaultDuration(EventCode.SlowOpenMs, durationMs = 750L))

        val saved = assertIs<NoteSubmitResult.Saved>(
            ledger.addUserNote(NoteKind.UxPolish, "Settings back button needs more spacing", screenId = "settings"),
        )
        assertEquals(NoteKind.UxPolish, saved.note.kind)
        assertEquals(NoteStatus.Open, saved.note.status)
        assertEquals(LocalLedger.APP_ID, saved.note.app)
        assertEquals("1.9.1", saved.note.version)
        assertEquals("macos", saved.note.platform)
        assertEquals("settings", saved.note.screenId)

        val faultFile = dir.resolve("ledger").resolve(LedgerConstants.FAULT_JOURNAL_FILE)
        val notesFile = dir.resolve("ledger").resolve(LedgerConstants.USER_NOTES_FILE)
        assertTrue(Files.isRegularFile(faultFile))
        assertTrue(Files.isRegularFile(notesFile))

        val faults = ledger.faultEntries(now)
        assertEquals(2, faults.size)
        assertEquals(EventCode.DecodeFallback, faults[0].code)
        assertEquals(2, faults[0].count)
        assertEquals(DurationBucket.Ms500To2000, faults[1].bucket)

        val open = ledger.openNotes()
        assertEquals(1, open.size)
        assertEquals(saved.note.id, open.single().id)
    }

    @Test
    fun pruneDropsOldFaultsButRetainsOpenUserNotes() = withTempDir { dir ->
        val clock = AtomicLong(1_800_000_000L)
        val settings = MemorySettings()
        val ledger = LocalLedger(
            appDataDir = dir,
            settings = settings,
            version = "1.9.1",
            platform = "android",
            clockSecs = { clock.get() },
        )

        assertTrue(ledger.recordFault(EventCode.DbLockRetry))
        assertIs<NoteSubmitResult.Saved>(
            ledger.addUserNote(NoteKind.Bug, "Cast paused unexpectedly on resume", screenId = "cast"),
        )

        // Advance beyond the 15-day retention window.
        clock.addAndGet(LedgerConstants.MAX_AGE_SECS + 3600L)
        assertTrue(ledger.pruneFaults())

        // Old fault entry is pruned, open user note is NEVER auto-pruned.
        assertEquals(0, ledger.faultEntries().size)
        assertEquals(1, ledger.openNotesCount())

        // Recording a fresh note keeps both open.
        assertIs<NoteSubmitResult.Saved>(
            ledger.addUserNote(NoteKind.Idea, "Remember last volume per TV", screenId = "cast"),
        )
        assertEquals(2, ledger.openNotesCount())
    }

    @Test
    fun rejectsSecretsAndAllowsNormalNotes() = withTempDir { dir ->
        val settings = MemorySettings()
        val ledger = LocalLedger(
            appDataDir = dir,
            settings = settings,
            version = "1.9.1",
            platform = "windows",
            clockSecs = { 1_800_000_000L },
        )

        val secretSamples = listOf(
            "password=hunter2please",
            "api_key: supersecretvalue123",
            "Authorization: Bearer abcdefghijklmnopqrstuvwxyz",
            "ghp_1234567890abcdefghij1234567890",
            "sk-1234567890abcdefghij1234567890",
            "-----BEGIN RSA PRIVATE KEY-----",
            "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.dozjgNryP4J3jVmNHl0w5N_XgL0n3I9PlFUP0THsR8U",
            "https://alice:s3cr3t@example.com/stream.mp4",
            "pin=482910",
            "otp: 928374",
        )
        for (sample in secretSamples) {
            assertEquals(
                NoteSubmitResult.RejectedSecret,
                ledger.addUserNote(NoteKind.Bug, sample),
                "Expected secret rejection for: $sample",
            )
        }
        assertEquals(0, ledger.openNotesCount())
        assertEquals(NoteSubmitResult.Empty, ledger.addUserNote(NoteKind.Idea, "   \n  "))

        val normal = listOf(
            "Password screen label clips on small TV",
            "Search button feels slow to respond on wake",
            "Would love a keyboard shortcut for mute",
        )
        for (note in normal) {
            assertIs<NoteSubmitResult.Saved>(
                ledger.addUserNote(NoteKind.UxPolish, note),
                "Expected normal note to be accepted: $note",
            )
        }
        assertEquals(3, ledger.openNotesCount())
    }

    @Test
    fun faultTogglePersistsAndBlocksOnlyAutoFaults() = withTempDir { dir ->
        val now = 1_800_000_000L
        val settings = MemorySettings()
        val ledger = LocalLedger(
            appDataDir = dir,
            settings = settings,
            version = "1.9.1",
            platform = "google-tv",
            clockSecs = { now },
        )

        assertTrue(ledger.faultJournalEnabled)
        assertTrue(ledger.recordFault(EventCode.SettingsRecovered))
        assertEquals(1, ledger.faultEntries(now).size)

        ledger.faultJournalEnabled = false
        assertFalse(settings.isFaultJournalEnabled())
        assertFalse(ledger.recordFault(EventCode.IndexRecovered))
        assertFalse(ledger.recordFaultDuration(EventCode.SlowOpenMs, 1200L))
        assertEquals(1, ledger.faultEntries(now).size)

        // New instance sharing the same SettingsStore sees the persisted off state.
        val reloaded = LocalLedger(
            appDataDir = dir,
            settings = settings,
            version = "1.9.1",
            platform = "google-tv",
            clockSecs = { now },
        )
        assertFalse(reloaded.faultJournalEnabled)

        // Manual user notes still work when automatic fault logging is disabled.
        assertIs<NoteSubmitResult.Saved>(reloaded.addUserNote(NoteKind.Bug, "Remote back key exited early"))
        assertEquals(1, reloaded.openNotesCount())

        reloaded.faultJournalEnabled = true
        assertTrue(reloaded.recordFault(EventCode.OpPermissionDenied))
        assertEquals(2, reloaded.faultEntries(now).size)
    }

    @Test
    fun concurrentAppendsPreserveAllEntries() = withTempDir { dir ->
        val now = 1_800_000_000L
        val settings = MemorySettings()
        val ledger = LocalLedger(
            appDataDir = dir,
            settings = settings,
            version = "1.9.1",
            platform = "macos",
            clockSecs = { now },
        )

        val threads = 6
        val perThread = 5
        val pool = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        repeat(threads) { t ->
            pool.execute {
                try {
                    start.await()
                    repeat(perThread) { i ->
                        ledger.recordFault(EventCode.SlowOpenMs)
                        ledger.addUserNote(NoteKind.Idea, "Note $t-$i", screenId = "settings")
                    }
                } finally {
                    done.countDown()
                }
            }
        }
        start.countDown()
        done.await()
        pool.shutdown()

        assertEquals(threads * perThread, ledger.faultEntries(now).size)
        assertEquals(threads * perThread, ledger.openNotesCount())
    }
}
