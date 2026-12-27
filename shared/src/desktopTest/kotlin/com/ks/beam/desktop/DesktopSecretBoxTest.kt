package com.ks.beam.desktop

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DesktopSecretBoxTest {
    @Test fun dpapiScriptNeverLeavesTryWithoutCatch() {
        val protect = DesktopSecretBox.dpapiScript("Protect", missingExitCode = null)
        val unprotect = DesktopSecretBox.dpapiScript("Unprotect", missingExitCode = 44)
        for ((name, script) in listOf("Protect" to protect, "Unprotect" to unprotect)) {
            if (script.contains("try{")) {
                assertTrue(script.contains("catch"), "$name script has try{ without catch: $script")
            }
        }
        assertFalse(protect.contains("try{"), "Protect should omit try{} so real stderr is preserved")
        assertTrue(protect.contains("::Protect("))
        assertTrue(unprotect.contains("try{") && unprotect.contains("catch") && unprotect.contains("exit 44"))
        assertTrue(unprotect.contains("::Unprotect("))
    }

    @Test fun windowsDpapiProtectsAndReopensKeyInFreshFolder() {
        val os = System.getProperty("os.name").orEmpty()
        if (!os.startsWith("Windows")) return
        val dir = Files.createTempDirectory("ks-beam-dpapi-test-")
        try {
            val refFile = dir.resolve("live-master.ref")
            val pairingFile = dir.resolve("live-pairing.enc").toFile()
            val sample = "kiran-beam-dpapi-roundtrip-check".toByteArray(Charsets.UTF_8)

            val first = assertNotNull(DesktopSecretBox.create("com.ks.beam.test", refFile, os, pairingFile))
            val sealed = first.wrap(sample)
            assertTrue(Files.isRegularFile(refFile), "DPAPI Protect must create live-master.ref")

            val second = assertNotNull(DesktopSecretBox.create("com.ks.beam.test", refFile, os, pairingFile))
            assertContentEquals(sample, second.unwrap(sealed), "reopened DPAPI master key must decrypt identically")
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
