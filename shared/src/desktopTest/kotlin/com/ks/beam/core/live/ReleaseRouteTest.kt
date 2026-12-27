package com.ks.beam.core.live

import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Verifies `.github/workflows/release.yml` routes every tag kind strictly to the right workflow. */
class ReleaseRouteTest {
    private val root: File = generateSequence(File(".").absoluteFile) { it.parentFile }
        .first { File(it, ".github/workflows/release.yml").isFile }
    private val workflowText: String = File(root, ".github/workflows/release.yml").readText().replace("\r\n", "\n")
    private val routeScript: String = workflowText
        .substringAfter("# release-route script: begin\n")
        .substringBefore("# release-route script: end")
        .lines()
        .joinToString("\n") { it.removePrefix("          ") }

    private fun shellExecutable(): String {
        if (!System.getProperty("os.name").orEmpty().startsWith("Windows")) return "sh"
        return listOf(
            "C:\\Program Files\\Git\\bin\\sh.exe",
            "C:\\Program Files\\Git\\usr\\bin\\sh.exe",
        ).firstOrNull { File(it).isFile } ?: "sh"
    }

    private fun runRoute(eventName: String, refName: String, inputPlatform: String = "", inputVersion: String = ""): Pair<Int, Map<String, String>> {
        val scriptFile = File.createTempFile("ks-beam-route-", ".sh")
        try {
            scriptFile.writeText(routeScript + "\n", Charsets.UTF_8)
            val pb = ProcessBuilder(shellExecutable(), scriptFile.absolutePath).redirectErrorStream(true)
            pb.environment().apply {
                put("EVENT_NAME", eventName)
                put("REF_NAME", refName)
                put("INPUT_PLATFORM", inputPlatform)
                put("INPUT_VERSION", inputVersion)
                remove("GITHUB_OUTPUT")
            }
            val proc = pb.start()
            val out = proc.inputStream.bufferedReader().readText().replace("\r\n", "\n")
            assertTrue(proc.waitFor(10, TimeUnit.SECONDS), "route script timed out")
            val code = proc.exitValue()
            val map = out.lineSequence()
                .filter { '=' in it && !it.startsWith("::") }
                .associate { it.substringBefore('=') to it.substringAfter('=') }
            return code to (map + ("__raw" to out))
        } finally {
            scriptFile.delete()
        }
    }

    @Test fun allFiveTagKindsRouteCorrectly() {
        val (macRc, mac) = runRoute("push", "mac-v1.9.0")
        assertEquals(0, macRc, mac["__raw"])
        assertEquals("own", mac["mode"])
        assertEquals("mac", mac["platform"])
        assertEquals("1.9.0", mac["version"])

        val (winRc, win) = runRoute("push", "windows-v1.9.0")
        assertEquals(0, winRc, win["__raw"])
        assertEquals("own", win["mode"])
        assertEquals("windows", win["platform"])
        assertEquals("1.9.0", win["version"])

        val (andRc, and) = runRoute("push", "android-v1.9.0")
        assertEquals(0, andRc, and["__raw"])
        assertEquals("kotlin", and["mode"])
        assertEquals("android", and["platform"])
        assertEquals("1.9.0", and["version"])

        val (tvRc, tv) = runRoute("push", "google-tv-v1.9.0")
        assertEquals(0, tvRc, tv["__raw"])
        assertEquals("kotlin", tv["mode"])
        assertEquals("google-tv", tv["platform"])
        assertEquals("1.9.0", tv["version"])

        val (plainRc, plain) = runRoute("push", "v1.9.0")
        assertTrue(plainRc != 0, "plain v1.9.0 must be refused")
        assertTrue(plain["__raw"].orEmpty().contains("::error::"), "must explain refusal: ${plain["__raw"]}")
        assertTrue(plain["__raw"].orEmpty().contains("mac-v"), "must name platform tags")
    }

    @Test fun workflowDispatchMatchesTagRouting() {
        val (allRc, allOut) = runRoute("workflow_dispatch", "refs/heads/main", "all", "1.9.0")
        assertTrue(allRc != 0, "platform=all must be refused")
        assertTrue(allOut["__raw"].orEmpty().contains("::error::"))

        val (macRc, mac) = runRoute("workflow_dispatch", "refs/heads/main", "mac", "1.9.0")
        assertEquals(0, macRc)
        assertEquals("own", mac["mode"])

        val (winRc, win) = runRoute("workflow_dispatch", "refs/heads/main", "windows", "1.9.0")
        assertEquals(0, winRc)
        assertEquals("own", win["mode"])

        val (andRc, and) = runRoute("workflow_dispatch", "refs/heads/main", "android", "1.9.0")
        assertEquals(0, andRc)
        assertEquals("kotlin", and["mode"])
    }

    @Test fun desktopPathUsesOnlyOwnReleasePublishAndNeverBuildsOnGithub() {
        assertTrue(workflowText.contains("own-release-publish.yml@release"))
        assertTrue(workflowText.contains("if: needs.route.outputs.mode == 'own'"))
        assertTrue(workflowText.contains("if: needs.route.outputs.mode == 'kotlin'"))
        val ownSection = workflowText.substringAfter("publish-own:").substringBefore("# ---- Android & Google TV")
        assertFalse(ownSection.contains("kotlin-app-release.yml"), "desktop must never fall back to kotlin-app-release.yml")
        assertFalse(ownSection.contains("packageReleaseDmg"), "desktop must never build at GitHub")
        assertFalse(ownSection.contains("packageReleaseMsi"), "desktop must never build at GitHub")
    }

    @Test fun ownReleasePublishFailsClearlyWithoutUploadedDraft() {
        val ownPublish = listOf(
            File(root, "ks-utility/.github/workflows/own-release-publish.yml"),
            File(root, "../ks-core-sync-lock/.github/workflows/own-release-publish.yml"),
        ).firstOrNull { it.isFile } ?: return
        val text = ownPublish.readText()
        assertTrue(text.contains("fetch-draft"), "own-release-publish must require an uploaded draft")
        assertTrue(text.contains("verify-draft"), "own-release-publish must verify the uploaded draft")
        assertFalse(text.contains("packageReleaseDmg"), "own-release-publish must never build Mac at GitHub")
        assertFalse(text.contains("packageReleaseMsi"), "own-release-publish must never build Windows at GitHub")
    }
}
