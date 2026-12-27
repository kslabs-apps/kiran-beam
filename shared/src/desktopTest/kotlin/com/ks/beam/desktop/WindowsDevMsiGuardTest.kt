package com.ks.beam.desktop

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Guards that Windows DEV MSI builds install side-by-side and never touch production Kiran Beam. */
class WindowsDevMsiGuardTest {
    private val root: File = generateSequence(File(".").absoluteFile) { it.parentFile }
        .first { File(it, "release-build.json").isFile }

    @Test fun windowsDevMsiUsesSeparateIdentityAndUpgradeUuid() {
        val winGradle = File(root, "desktop/windows/build.gradle.kts").readText()
        assertTrue(winGradle.contains("val windowsAppName = if (devVariant) \"Kiran Beam DEV\" else \"Kiran Beam\""))
        assertTrue(winGradle.contains("val windowsMenuGroup = if (devVariant) \"KS-Suite DEV\" else \"KS-Suite\""))
        val uuidMatch = Regex("""val windowsUpgradeUuid = if \(devVariant\) "([0-9a-f-]+)" else "([0-9a-f-]+)"""").find(winGradle)
        assertTrue(uuidMatch != null, "windowsUpgradeUuid must differ between dev and prod")
        val (devUuid, prodUuid) = uuidMatch.destructured
        assertEqualsProdUuid(prodUuid)
        assertNotEquals(prodUuid, devUuid, "DEV MSI must never share production UpgradeCode")
        assertTrue(winGradle.contains("upgradeUuid = windowsUpgradeUuid"))
        assertTrue(winGradle.contains("menuGroup = windowsMenuGroup"))
        assertTrue(winGradle.contains("packageName = windowsAppName"))
    }

    private fun assertEqualsProdUuid(prodUuid: String) {
        assertTrue(prodUuid == "98224424-ed1e-4649-bd85-390c159d53c9", "production UpgradeCode must never change, got $prodUuid")
    }

    @Test fun sharedDevGuardKeepsReleaseAndSignedTasksBlocked() {
        val sharedGradle = File(root, "shared/build.gradle.kts").readText()
        val blockedLine = sharedGradle.lineSequence().first { it.contains("val blocked = listOf(") }
        for (word in listOf("\"release\"", "\"packagedmg\"", "\"packagedistribution\"", "\"packageuberjar\"", "\"packagesigneddmg\"")) {
            assertTrue(blockedLine.contains(word), "DEV guard must still block $word: $blockedLine")
        }
        // packageReleaseMsi is blocked by "release"; non-release packageMsi is allowed for DEV side-by-side MSI.
        assertTrue("packageReleaseMsi".contains("release", ignoreCase = true))
        assertFalse(blockedLine.contains("\"packagemsi\""), "non-release packageMsi must be allowed for DEV MSI")
    }

    @Test fun releaseBuildJsonPackagesWindowsDevMsiFromMainOutput() {
        val cfg = File(root, "release-build.json").readText()
        assertTrue(cfg.contains(":desktop:windows:packageMsi"))
        assertTrue(cfg.contains("main/msi/*.msi"))
        assertTrue(cfg.contains("main-release/msi/*.msi"))
    }
}
