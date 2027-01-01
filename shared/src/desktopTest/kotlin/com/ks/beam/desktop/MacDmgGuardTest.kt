package com.ks.beam.desktop

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class MacDmgGuardTest {
    private val root: File = generateSequence(File(".").absoluteFile) { it.parentFile }
        .first { File(it, "release-build.json").isFile }

    @Test fun makeDmgChecksDylibsBeforeCreatingDmg() {
        val script = File(root, "scripts/mac/make-dmg.sh").readText()
        val otoolIdx = script.indexOf("otool -L")
        val hdiutilIdx = script.indexOf("hdiutil create")
        assertTrue(otoolIdx >= 0, "make-dmg.sh must run otool -L")
        assertTrue(hdiutilIdx > otoolIdx, "otool -L check must run before hdiutil create")
        assertTrue(script.contains("/opt/homebrew/"), "make-dmg.sh must reject /opt/homebrew/")
        assertTrue(script.contains("/usr/local/"), "make-dmg.sh must reject /usr/local/")
        assertTrue(script.contains("-format ULMO"), "make-dmg.sh must create LZMA (ULMO) images")
        assertFalse(script.contains("-format UDZO"), "make-dmg.sh must not use zlib (UDZO)")
        assertTrue(script.contains("hdiutil verify"), "make-dmg.sh must verify the created dmg")
    }

    @Test fun makeDmgRejectsHomebrewAndUsrLocalDylibs() {
        if (System.getProperty("os.name").orEmpty().startsWith("Windows")) return
        val script = File(root, "scripts/mac/make-dmg.sh")
        val tmp = Files.createTempDirectory("ks-beam-dmg-guard-").toFile()
        try {
            val bin = File(tmp, "bin").apply { mkdirs() }
            val app = File(tmp, "Kiran Beam.app/Contents/runtime").apply { mkdirs() }
            val dylib = File(app, "libsample.dylib").apply { writeText("stub") }
            val hdiutilMarker = File(tmp, "hdiutil-called")
            val hdiutil = File(bin, "hdiutil").apply {
                writeText("#!/bin/sh\necho called > \"${hdiutilMarker.path}\"\nexit 0\n")
                setExecutable(true)
            }
            val ditto = File(bin, "ditto").apply {
                writeText("#!/bin/sh\ncp -R \"\$1\" \"\$2\"\n")
                setExecutable(true)
            }
            assertTrue(hdiutil.canExecute() && ditto.canExecute())

            for (badRef in listOf("/opt/homebrew/opt/freetype/lib/libfreetype.6.dylib", "/usr/local/lib/libpng16.16.dylib")) {
                hdiutilMarker.delete()
                File(bin, "otool").apply {
                    writeText("#!/bin/sh\necho \"\$2:\"\necho \"\t$badRef (compatibility version 1.0.0)\"\n")
                    setExecutable(true)
                }
                val pb = ProcessBuilder("sh", script.path, File(tmp, "Kiran Beam.app").path, File(tmp, "out.dmg").path)
                pb.environment()["PATH"] = "${bin.path}:${System.getenv("PATH")}"
                pb.redirectErrorStream(true)
                val proc = pb.start()
                val out = proc.inputStream.bufferedReader().readText()
                val code = proc.waitFor()
                assertNotEquals(0, code, "expected failure for $badRef")
                assertTrue(out.contains(dylib.name), "error must name offending dylib: $out")
                assertTrue(out.contains(badRef), "error must print offending path: $out")
                assertFalse(hdiutilMarker.exists(), "hdiutil must not run when bad dylib is found")
            }

            // System-only dylib links pass the check and proceed to hdiutil create.
            hdiutilMarker.delete()
            File(bin, "otool").apply {
                writeText("#!/bin/sh\necho \"\$2:\"\necho \"\t/usr/lib/libSystem.B.dylib (compatibility version 1.0.0)\"\n")
                setExecutable(true)
            }
            val pb = ProcessBuilder("sh", script.path, File(tmp, "Kiran Beam.app").path, File(tmp, "out.dmg").path)
            pb.environment()["PATH"] = "${bin.path}:${System.getenv("PATH")}"
            pb.redirectErrorStream(true)
            val proc = pb.start()
            val out = proc.inputStream.bufferedReader().readText()
            assertTrue(proc.waitFor() == 0, "expected success for system dylib: $out")
            assertTrue(hdiutilMarker.exists(), "hdiutil should run when only system dylibs are linked")
        } finally {
            tmp.deleteRecursively()
        }
    }
}
