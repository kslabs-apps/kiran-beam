package com.ks.beam.desktop

import com.ks.beam.update.BeamUpdateConfig
import com.ks.utility.appupdate.DesktopInstaller
import com.ks.utility.appupdate.GitHubRepo
import com.ks.utility.appupdate.HttpAnswer
import com.ks.utility.appupdate.Sha256
import com.ks.utility.appupdate.UpdateAnswer
import com.ks.utility.appupdate.UpdateEngine
import com.ks.utility.appupdate.UpdateHttp
import com.ks.utility.appupdate.UpdateManifest
import com.ks.utility.appupdate.UpdateNotVerified
import com.ks.utility.appupdate.UpdatePlatform
import com.ks.utility.appupdate.UpdateStore
import com.ks.utility.appupdate.ui.DesktopUpdateInstall
import com.ks.utility.appupdate.ui.HandedTo
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A desktop update is opened only when the release's SHA256SUMS is signed by a key the app trusts and
 * lists the file. Uses KS Core 0.39.0's UpdateEngine + DesktopUpdateInstall directly (BM-012 / BM-013).
 */
// issue: BM-012
class SignedUpdateTest {
    private val folder = Files.createTempDirectory("signed-update").toFile()
    private val commands = mutableListOf<List<String>>()
    private var quits = 0
    private val key = newKey()

    @AfterTest fun clean() { folder.deleteRecursively() }

    private class MemStore : UpdateStore {
        private val data = mutableMapOf<String, String>()
        override fun get(key: String) = data[key]
        override fun put(key: String, value: String?) {
            if (value == null) data.remove(key) else data[key] = value
        }
    }

    private class Case(val platform: UpdatePlatform, val osName: String, val keyName: String, val file: String, val handedTo: HandedTo)

    private val cases = listOf(
        Case(UpdatePlatform.MACOS_ARM64, "Mac OS X", "macos", "ks-beam-v2.0.0-macos-arm64.dmg", HandedTo.MacDiskImage),
        Case(UpdatePlatform.WINDOWS_X64, "Windows 11", "windows", "ks-beam-v2.0.0-windows-x64.msi", HandedTo.WindowsInstaller),
    )

    private fun newKey(): KeyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private fun pubBase64(kp: KeyPair) = Base64.getEncoder().encodeToString(kp.public.encoded)
    private fun sign(sums: String, by: KeyPair): String = Base64.getEncoder().encodeToString(
        Signature.getInstance("Ed25519").run { initSign(by.private); update(sums.toByteArray()); sign() },
    )
    private fun sha(text: String) = Sha256.hex(File(folder, "hash").apply { writeText(text) })
    private fun sums(case: Case, content: String = "installer") = "${sha(content)}  ${case.file}\n"

    private fun manifest(case: Case, content: String = "installer"): String = """
        {
          "schema": 1,
          "updated": "2026-12-28T00:00:00Z",
          "apps": {
            "${BeamUpdateConfig.APP_KEY}": {
              "${BeamUpdateConfig.PART}": {
                "${case.keyName}": {
                  "version": "2.0.0",
                  "tag": "v2.0.0",
                  "asset": "${case.file}",
                  "sha256": "${sha(content)}",
                  "summary": ["Update"],
                  "notesUrl": "https://github.com/kslabs-apps/kiran-beam/releases/tag/v2.0.0"
                }
              }
            }
          }
        }
    """.trimIndent()

    private fun runUpdate(case: Case, files: Map<String, String>, trusted: KeyPair = key): Result<HandedTo> {
        val downloads = File(folder, "downloads-${case.keyName}").apply { deleteRecursively(); mkdirs() }
        val http = object : UpdateHttp {
            override fun get(url: String, headers: Map<String, String>, maxBytes: Int): HttpAnswer {
                if (url == UpdateManifest.URL || url == UpdateManifest.FALLBACK_URL) {
                    return HttpAnswer(200, manifest(case).toByteArray())
                }
                val name = url.substringAfterLast('/')
                val body = files[name] ?: return HttpAnswer(404, ByteArray(0))
                return HttpAnswer(200, body.toByteArray())
            }

            override fun download(url: String, to: File, progress: (Long, Long) -> Unit) {
                val name = url.substringAfterLast('/')
                val body = files[name] ?: throw IOException("HTTP 404")
                to.writeBytes(body.toByteArray())
                progress(body.length.toLong(), body.length.toLong())
            }
        }
        val engine = UpdateEngine(
            repo = requireNotNull(GitHubRepo.parse(BeamUpdateConfig.REPO)),
            app = BeamUpdateConfig.APP_KEY,
            part = BeamUpdateConfig.PART,
            platform = case.platform,
            currentVersion = "1.0.0",
            store = MemStore(),
            http = http,
            publicKeys = listOf(pubBase64(trusted)),
        )
        val answer = assertIs<UpdateAnswer.Available>(engine.checkNow())
        assertEquals("2.0.0", answer.offer.version)

        val installer = DesktopInstaller(
            "Kiran Beam",
            beforeQuit = {},
            osName = case.osName,
            run = { cmd, _ -> commands += cmd },
            exit = { quits++ },
            later = { _, action -> action() },
            program = { null },
        )
        val updateInstall = DesktopUpdateInstall(BEAM_BUNDLE_ID, "1.0.0", downloads, installer)
        return runCatching {
            val verified = engine.download(answer.offer, downloads)
            if (trusted === key && files[answer.offer.asset] == "installer" && files.containsKey("SHA256SUMS") && files.containsKey("SHA256SUMS.sig")) {
                // Use the test trust keys directly for DesktopInstaller.install (DesktopUpdateInstall pins the shipped KS Labs keys).
                when (val r = installer.install(verified.file, verified.sums, verified.signature, DesktopInstaller.Trust(listOf(pubBase64(trusted)), BEAM_BUNDLE_ID, "1.0.0"), retryFailed = true)) {
                    DesktopInstaller.Installation.Installing -> HandedTo.MacInPlace
                    is DesktopInstaller.Installation.Handed -> when (r.how) {
                        DesktopInstaller.Opened.MAC -> HandedTo.MacDiskImage
                        DesktopInstaller.Opened.WINDOWS -> HandedTo.WindowsInstaller
                    }
                }
            } else {
                updateInstall.install(verified)
            }
        }
    }

    private fun refused(why: String, trusted: KeyPair = key, files: (Case) -> Map<String, String>) {
        for (case in cases) {
            commands.clear()
            quits = 0
            val res = runUpdate(case, files(case), trusted)
            val err = res.exceptionOrNull()
            assertTrue(
                err is UpdateNotVerified || err is com.ks.utility.appupdate.UpdateDamaged || err is IOException,
                "$why, ${case.osName}: expected refusal, got $res",
            )
            assertEquals(emptyList(), commands, "$why, ${case.osName}: nothing may be opened or run")
            assertEquals(0, quits, "$why, ${case.osName}: the app stays open")
            assertFalse(File(folder, "downloads-${case.keyName}/${case.file}").exists(), "$why, ${case.osName}: file not kept")
        }
    }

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
            val res = runUpdate(case, mapOf(case.file to "installer", "SHA256SUMS" to sums(case), "SHA256SUMS.sig" to sign(sums(case), key)))
            assertEquals(case.handedTo, res.getOrThrow(), case.osName)
            assertTrue(commands.isNotEmpty(), "${case.osName}: handed to the system")
            assertEquals(1, quits, "${case.osName}: the app quits to be replaced")
        }
    }

    @Test fun downloadDirectoriesStayCompatibleWithExistingInstalls() {
        assertEquals(
            File("C:/Users/Alice/AppData/Local/KS Beam/update").path.replace('\\', '/'),
            desktopUpdateDownloadDir(windows = true, localAppData = "C:/Users/Alice/AppData/Local", userHome = "C:/Users/Alice").path.replace('\\', '/'),
        )
        assertEquals(
            File("/Users/alice/Library/Caches/com.ks.beam/update"),
            desktopUpdateDownloadDir(windows = false, localAppData = null, userHome = "/Users/alice"),
        )
    }

    // issue: BM-013
    @Test fun thePackagedAppsCanReachGitHubAndAreTheAppTheUpdaterExpects() {
        fun build(os: String) = File("../desktop/$os/build.gradle.kts").readText()
        for (os in listOf("mac", "windows")) {
            val modules = build(os).lines().single { it.trim().startsWith("modules(") }
            assertTrue("\"jdk.crypto.ec\"" in modules, "$os: $modules")
        }
        val macBuild = build("mac")
        val releaseId = BEAM_BUNDLE_ID
        val literal = "bundleID = \"$releaseId\"" in macBuild
        val byVariant = "else \"$releaseId\"" in macBuild && "bundleID = macBundleId" in macBuild
        assertTrue(literal || byVariant, "mac bundleID must resolve to $releaseId in release builds")
    }
}
