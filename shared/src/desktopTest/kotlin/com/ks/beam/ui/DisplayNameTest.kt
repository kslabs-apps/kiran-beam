package com.ks.beam.ui

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DisplayNameTest {
    private val expected = "Kiran Beam"
    private val root: File = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
        .first { File(it, "ks-suite.json").isFile }

    @Test
    fun publicNameMatchesEverywhere() {
        val suiteJson = File(root, "ks-suite.json").readText()
        assertTrue(Regex(""""name"\s*:\s*"$expected"""").containsMatchIn(suiteJson), "ks-suite.json name should be $expected")

        val en = File(root, "shared/src/commonMain/lang/en.json").readText()
        val hi = File(root, "shared/src/commonMain/lang/hi.json").readText()
        assertTrue(Regex(""""app\.name"\s*:\s*"$expected"""").containsMatchIn(en), "en.json app.name should be $expected")
        assertTrue(Regex(""""app\.name"\s*:\s*"$expected"""").containsMatchIn(hi), "hi.json app.name should be $expected")

        val manifest = File(root, "shared/src/androidMain/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("""android:label="$expected""""), "AndroidManifest.xml label should be $expected")

        val releaseYml = File(root, ".github/workflows/release.yml").readText()
        assertTrue(releaseYml.contains("display-name: $expected"), "release.yml display-name should be $expected")
        assertTrue(releaseYml.contains("""renamed-from: "KS Beam""""), "release.yml should keep renamed-from: \"KS Beam\"")
    }

    @Test
    fun noStrayUserFacingOldName() {
        val files = listOf(
            "ks-suite.json",
            "shared/src/commonMain/lang/en.json",
            "shared/src/commonMain/lang/hi.json",
            "shared/src/androidMain/AndroidManifest.xml",
            "desktop/mac/build.gradle.kts",
            "desktop/windows/build.gradle.kts",
            "desktop/mac/src/main/kotlin/com/ks/beam/mac/Main.kt",
            "shared/src/desktopMain/kotlin/com/ks/beam/desktop/DesktopApp.kt",
            "shared/src/jvmSharedMain/kotlin/com/ks/beam/core/receiver/RendererServer.kt",
            ".github/workflows/ci.yml",
            "README.md",
        )
        val offenders = files.flatMap { path ->
            File(root, path).readLines().mapIndexedNotNull { idx, line ->
                val trimmed = line.trim()
                val isComment = trimmed.startsWith("//") || trimmed.startsWith("/*") || trimmed.startsWith("*") || trimmed.startsWith("<!--") || trimmed.startsWith("#")
                if (!isComment && line.contains("KS Beam")) "$path:${idx + 1}: $trimmed" else null
            }
        }
        assertEquals(emptyList(), offenders, "Found stray user-facing 'KS Beam' strings:\n${offenders.joinToString("\n")}")
    }
}
