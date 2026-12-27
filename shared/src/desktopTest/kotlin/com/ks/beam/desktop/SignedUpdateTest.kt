package com.ks.beam.desktop

import com.ks.beam.ui.SettingsStore
import com.ks.beam.update.GitHubUpdater
import com.ks.beam.update.OpenedOn
import com.ks.beam.update.SignedSums
import com.ks.beam.update.UpdateFailure
import com.ks.beam.update.UpdateInstaller
import com.ks.beam.update.UpdateRefused
import com.ks.beam.update.UpdateStatus
import com.ks.utility.appupdate.DesktopInstaller
import com.ks.utility.appupdate.Sha256
import com.ks.utility.appupdate.UpdatePlatform
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import java.io.File
import java.nio.file.Files
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A desktop update is opened only when the release's SHA256SUMS is signed by a key the app trusts and
 * lists the file. The whole path runs, from the release list to ks-core's DesktopInstaller; the keys are
 * made here, and the commands that would open the installer are only recorded.
 */
// issue: BM-012
class SignedUpdateTest {
    private val folder = Files.createTempDirectory("signed-update").toFile()
    private val root = File(folder, "aiDevTest").apply { mkdirs() }
    private val commands = mutableListOf<List<String>>()
    private var quits = 0
    private val key = newKey()

    @AfterTest fun clean() { folder.deleteRecursively() }

    private object NoSettings : SettingsStore {
        override fun getString(key: String): String? = null
        override fun putString(key: String, value: String) {}
    }

    private class Case(val platform: UpdatePlatform, val osName: String, val file: String, val openedOn: OpenedOn)

    private val cases = listOf(
        Case(UpdatePlatform.MACOS_ARM64, "Mac OS X", "ks-beam-v2.0.0-macos-arm64.dmg", OpenedOn.Mac),
        Case(UpdatePlatform.WINDOWS_X64, "Windows 11", "ks-beam-v2.0.0-windows-x64.msi", OpenedOn.Windows),
    )

    private fun newKey(): KeyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private fun sign(sums: String, by: KeyPair): String = Base64.getEncoder().encodeToString(
        Signature.getInstance("Ed25519").run { initSign(by.private); update(sums.toByteArray()); sign() },
    )
    private fun sha(text: String) = Sha256.hex(File(root, "hash").apply { writeText(text) })

    /** Presses "Download and install" for a release that holds [files] (name to content); returns what the app says. */
    private fun update(case: Case, files: Map<String, String>, trusted: KeyPair = key): UpdateStatus {
        val base = "https://github.com/kslabs-apps/kiran-beam/releases/download/v2.0.0"
        val assets = files.entries.joinToString(",") { (name, content) ->
            """{"name":"$name","size":${content.length},"browser_download_url":"$base/$name","digest":"sha256:${sha(content)}"}"""
        }
        val downloads = File(root, "downloads")
        val real = BeamDesktopInstaller(
            DesktopInstaller(
                "Kiran Beam", beforeQuit = {}, osName = case.osName, run = { command, _ -> commands += command },
                exit = { quits++ }, later = { _, action -> action() }, program = { null },
            ),
            DesktopInstaller.Trust(listOf(Base64.getEncoder().encodeToString(trusted.public.encoded)), "com.ks.beam", "1.0.0"),
        )
        val updater = GitHubUpdater(
            "1.0.0", case.platform, NoSettings,
            object : UpdateInstaller by real { override fun downloadDir() = downloads },
            scope = CoroutineScope(Dispatchers.Unconfined),
            fetch = { """[{"tag_name":"v2.0.0","draft":false,"prerelease":false,"assets":[$assets]}]""" },
            fetchFile = { url, to, _ -> to.writeText(files.getValue(url.substringAfterLast('/'))) },
        )
        updater.check(silent = false)
        assertEquals("2.0.0", (updater.status.value as UpdateStatus.Available).version)
        updater.install()
        return updater.status.value
    }

    private fun refused(why: String, trusted: KeyPair = key, files: (Case) -> Map<String, String>) {
        for (case in cases) {
            assertEquals(UpdateStatus.Failed(UpdateFailure.Refused), update(case, files(case), trusted), "$why, ${case.osName}")
            assertEquals(emptyList(), commands, "$why, ${case.osName}: nothing may be opened or run")
            assertEquals(0, quits, "$why, ${case.osName}: the app stays open")
            assertFalse(File(root, "downloads/${case.file}").exists(), "$why, ${case.osName}: the file is not kept")
        }
    }

    private fun sums(case: Case, content: String = "installer") = "${sha(content)}  ${case.file}\n"

    @Test fun aReleaseWithoutChecksumsIsRefused() = refused("no SHA256SUMS") { mapOf(it.file to "installer") }

    @Test fun aSignatureWithoutChecksumsIsRefused() =
        refused("only the signature") { mapOf(it.file to "installer", "SHA256SUMS.sig" to sign(sums(it), key)) }

    @Test fun checksumsWithoutASignatureAreRefused() =
        refused("no SHA256SUMS.sig") { mapOf(it.file to "installer", "SHA256SUMS" to sums(it)) }

    @Test fun aSignatureByAnotherKeyIsRefused() {
        val stranger = newKey()
        refused("another key") { mapOf(it.file to "installer", "SHA256SUMS" to sums(it), "SHA256SUMS.sig" to sign(sums(it), stranger)) }
        refused("not a signature") { mapOf(it.file to "installer", "SHA256SUMS" to sums(it), "SHA256SUMS.sig" to "not a signature") }
    }

    @Test fun aFileThatIsNotTheOneSignedIsRefused() {
        refused("wrong hash") { mapOf(it.file to "swapped", "SHA256SUMS" to sums(it), "SHA256SUMS.sig" to sign(sums(it), key)) }
        val other = "${"0".repeat(64)}  another-file.dmg\n"
        refused("file not listed") { mapOf(it.file to "installer", "SHA256SUMS" to other, "SHA256SUMS.sig" to sign(other, key)) }
    }

    @Test fun aSignedUpdateIsOpened() {
        for (case in cases) {
            commands.clear()
            quits = 0
            val status = update(case, mapOf(case.file to "installer", "SHA256SUMS" to sums(case), "SHA256SUMS.sig" to sign(sums(case), key)))
            assertEquals(UpdateStatus.Opened(case.openedOn), status, case.osName)
            assertTrue(commands.isNotEmpty(), "${case.osName}: handed to the system")
            assertEquals(1, quits, "${case.osName}: the app quits to be replaced")
        }
    }

    /** What the app ships with trusts the suite's keys only, and has no way round the check. */
    @Test fun theShippedInstallerNeverOpensAnUncheckedFile() {
        val shipped = BeamDesktopInstaller("1.0.0") { error("must not quit") }
        val file = File(root, "x.dmg").apply { writeText("installer") }
        val signed = "${sha("installer")}  x.dmg\n"
        for (attempt in listOf<() -> Unit>(
            { shipped.open(file) },
            { shipped.install(file, SignedSums(signed.toByteArray(), null)) },
            { shipped.install(file, SignedSums(signed.toByteArray(), sign(signed, key))) },
        )) assertTrue(runCatching { attempt() }.exceptionOrNull() is UpdateRefused)
    }

    // issue: BM-013
    /** Without jdk.crypto.ec the packaged app cannot reach GitHub; with another bundle ID it would refuse every update. */
    @Test fun thePackagedAppsCanReachGitHubAndAreTheAppTheUpdaterExpects() {
        fun build(os: String) = File("../desktop/$os/build.gradle.kts").readText()
        for (os in listOf("mac", "windows")) {
            val modules = build(os).lines().single { it.trim().startsWith("modules(") }
            assertTrue("\"jdk.crypto.ec\"" in modules, "$os: $modules")
        }
        val macBuild = build("mac")
        val releaseId = BeamDesktopInstaller.BUNDLE_ID
        val literal = "bundleID = \"$releaseId\"" in macBuild
        val byVariant = "else \"$releaseId\"" in macBuild && "bundleID = macBundleId" in macBuild
        assertTrue(literal || byVariant, "mac bundleID must resolve to $releaseId in release builds")
    }
}
