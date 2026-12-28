package com.ks.beam.desktop

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class MacBuildAppScriptTest {
    private val root: File = generateSequence(File(".").absoluteFile) { it.parentFile }
        .first { File(it, "release-build.json").isFile }

    private fun copyBuildScript(repo: File): File {
        val dst = File(repo, "scripts/mac/build-app.sh").apply { parentFile.mkdirs() }
        File(root, "scripts/mac/build-app.sh").copyTo(dst, overwrite = true)
        dst.setExecutable(true)
        return dst
    }

    private fun makeFakeJdk(
        dir: File,
        versionOutput: String = "openjdk version \"17.0.14\" 2025-01-21\nOpenJDK Runtime Environment Temurin-17.0.14+7 (build 17.0.14+7)",
        releaseText: String = "IMPLEMENTOR=\"Eclipse Adoptium\"\nJAVA_VERSION=\"17.0.14\"\n",
        createDylib: Boolean = true,
    ): File {
        File(dir, "bin").mkdirs()
        File(dir, "lib").mkdirs()
        File(dir, "bin/java").apply {
            writeText("#!/bin/sh\ncat <<'EOF' >&2\n$versionOutput\nEOF\n")
            setExecutable(true)
        }
        File(dir, "release").writeText(releaseText)
        if (createDylib) File(dir, "lib/libjava.dylib").writeText("stub")
        return dir
    }

    @Test fun releaseBuildJsonWiresMacBuildAppWrapper() {
        val cfg = File(root, "release-build.json").readText()
        assertTrue(cfg.contains("\"sh\", \"scripts/mac/build-app.sh\", \":desktop:mac:createReleaseDistributable\", \"{version}\", \"prod\""))
        assertTrue(cfg.contains("\"sh\", \"scripts/mac/build-app.sh\", \":desktop:mac:createDistributable\", \"{version}\", \"dev\""))
    }

    @Test fun buildAppHasNoHardcodedUserPath() {
        val script = File(root, "scripts/mac/build-app.sh").readText()
        assertFalse(script.contains("/Users/kumarsumit"), "build-app.sh must not hardcode a username")
        assertTrue(script.contains("KS_TEMURIN_17_HOME"))
        assertTrue(script.contains("\$HOME/ks-build-tools/temurin-17.jdk/Contents/Home"))
        assertTrue(script.contains("/Library/Java/JavaVirtualMachines/temurin-17.jdk/Contents/Home"))
        assertTrue(script.contains("\$HOME/Library/Java/JavaVirtualMachines/temurin-17.jdk/Contents/Home"))
    }

    @Test fun deletesStaleRuntimesAndPassesTemurinFlags() {
        if (System.getProperty("os.name").orEmpty().startsWith("Windows")) return
        val tmp = Files.createTempDirectory("ks-beam-build-app-").toFile()
        try {
            val repo = File(tmp, "repo").apply { mkdirs() }
            val script = copyBuildScript(repo)
            val bin = File(tmp, "bin").apply { mkdirs() }
            val fakeHome = File(tmp, "home").apply { mkdirs() }
            val fakeSdk = File(fakeHome, "Library/Android/sdk").apply { mkdirs() }
            val jdk = makeFakeJdk(File(tmp, "temurin-17.jdk/Contents/Home"))
            val staleMain = File(repo, "desktop/mac/build/compose/tmp/main/runtime/old").apply { parentFile.mkdirs(); writeText("stale") }
            val staleRelease = File(repo, "desktop/mac/build/compose/tmp/main-release/runtime/old").apply { parentFile.mkdirs(); writeText("stale") }
            val argsLog = File(tmp, "gradle-args.txt")
            File(repo, "gradlew").apply {
                writeText(
                    """
                    #!/bin/sh
                    echo "JAVA_HOME=${'$'}JAVA_HOME" > "${argsLog.path}"
                    echo "KS_BUILD_JAVA_HOME=${'$'}KS_BUILD_JAVA_HOME" >> "${argsLog.path}"
                    echo "ANDROID_HOME=${'$'}ANDROID_HOME" >> "${argsLog.path}"
                    echo "ANDROID_SDK_ROOT=${'$'}ANDROID_SDK_ROOT" >> "${argsLog.path}"
                    echo "STALE_MAIN_EXISTS=$(test -e '${staleMain.parentFile.path}' && echo yes || echo no)" >> "${argsLog.path}"
                    echo "STALE_RELEASE_EXISTS=$(test -e '${staleRelease.parentFile.path}' && echo yes || echo no)" >> "${argsLog.path}"
                    for a in "${'$'}@"; do echo "ARG:${'$'}a" >> "${argsLog.path}"; done
                    exit 0
                    """.trimIndent() + "\n",
                )
                setExecutable(true)
            }
            File(bin, "otool").apply {
                writeText("#!/bin/sh\necho \"\$2:\"\necho \"\t/usr/lib/libSystem.B.dylib (compatibility version 1.0.0)\"\n")
                setExecutable(true)
            }

            val pb = ProcessBuilder("sh", script.path, ":desktop:mac:createReleaseDistributable", "1.9.1", "prod")
            pb.environment()["HOME"] = fakeHome.path
            pb.environment()["KS_TEMURIN_17_HOME"] = jdk.path
            pb.environment().remove("ANDROID_HOME")
            pb.environment().remove("ANDROID_SDK_ROOT")
            pb.environment()["PATH"] = "${bin.path}:${System.getenv("PATH")}"
            pb.redirectErrorStream(true)
            val proc = pb.start()
            val out = proc.inputStream.bufferedReader().readText()
            assertEquals(0, proc.waitFor(), "expected success, got: $out")
            assertFalse(staleMain.parentFile.exists(), "stale main runtime must be removed")
            assertFalse(staleRelease.parentFile.exists(), "stale main-release runtime must be removed")
            val logged = argsLog.readText()
            assertTrue(logged.contains("STALE_MAIN_EXISTS=no"), logged)
            assertTrue(logged.contains("STALE_RELEASE_EXISTS=no"), logged)
            assertTrue(logged.contains("JAVA_HOME=${jdk.path}"), logged)
            assertTrue(logged.contains("KS_BUILD_JAVA_HOME=${jdk.path}"), logged)
            assertTrue(logged.contains("ANDROID_HOME=${fakeSdk.path}"), logged)
            assertTrue(logged.contains("ANDROID_SDK_ROOT=${fakeSdk.path}"), logged)
            assertTrue(logged.contains("ARG:--no-daemon"), logged)
            assertTrue(logged.contains("ARG::desktop:mac:createReleaseDistributable"), logged)
            assertTrue(logged.contains("ARG:-PversionName=1.9.1"), logged)
            assertTrue(logged.contains("ARG:-PksVariant=prod"), logged)
            assertTrue(logged.contains("ARG:-Porg.gradle.java.installations.auto-detect=false"), logged)
            assertTrue(logged.contains("ARG:-Porg.gradle.java.installations.fromEnv=KS_BUILD_JAVA_HOME"), logged)
            assertTrue(logged.contains("ARG:-Porg.gradle.java.installations.paths=${jdk.path}"), logged)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test fun rejectsMissingNonTemurinWrongVersionAndBadDylibJdk() {
        if (System.getProperty("os.name").orEmpty().startsWith("Windows")) return
        val tmp = Files.createTempDirectory("ks-beam-build-app-reject-").toFile()
        try {
            val repo = File(tmp, "repo").apply { mkdirs() }
            val script = copyBuildScript(repo)
            val bin = File(tmp, "bin").apply { mkdirs() }
            val fakeHome = File(tmp, "home").apply { mkdirs() }
            val fakeSdk = File(fakeHome, "Library/Android/sdk").apply { mkdirs() }
            val gradleMarker = File(tmp, "gradle-called")
            File(repo, "gradlew").apply {
                writeText("#!/bin/sh\necho called > \"${gradleMarker.path}\"\nexit 0\n")
                setExecutable(true)
            }
            File(bin, "otool").apply {
                writeText("#!/bin/sh\necho \"\$2:\"\necho \"\t/usr/lib/libSystem.B.dylib (compatibility version 1.0.0)\"\n")
                setExecutable(true)
            }

            fun runWith(jdkEnv: String?): Pair<Int, String> {
                gradleMarker.delete()
                val pb = ProcessBuilder("sh", script.path, ":desktop:mac:createDistributable", "1.9.1", "dev")
                pb.environment()["HOME"] = fakeHome.path
                pb.environment()["ANDROID_HOME"] = fakeSdk.path
                if (jdkEnv != null) pb.environment()["KS_TEMURIN_17_HOME"] = jdkEnv
                else pb.environment().remove("KS_TEMURIN_17_HOME")
                pb.environment()["PATH"] = "${bin.path}:${System.getenv("PATH")}"
                pb.redirectErrorStream(true)
                val proc = pb.start()
                val out = proc.inputStream.bufferedReader().readText()
                return proc.waitFor() to out
            }

            // 1. Missing explicit KS_TEMURIN_17_HOME
            val (c1, o1) = runWith(File(tmp, "does-not-exist").path)
            assertNotEquals(0, c1, o1)
            assertFalse(gradleMarker.exists())

            // 2. Non-Temurin JDK (e.g. Homebrew OpenJDK)
            val nonTemurin = makeFakeJdk(
                File(tmp, "brew-jdk"),
                versionOutput = "openjdk version \"17.0.14\" 2025-01-21\nOpenJDK Runtime Environment Homebrew (build 17.0.14+0)",
                releaseText = "IMPLEMENTOR=\"Homebrew\"\nJAVA_VERSION=\"17.0.14\"\n",
            )
            val (c2, o2) = runWith(nonTemurin.path)
            assertNotEquals(0, c2, o2)
            assertTrue(o2.contains("non-Temurin"), o2)
            assertFalse(gradleMarker.exists())

            // 3. Wrong Java version (21 instead of 17)
            val java21 = makeFakeJdk(
                File(tmp, "temurin-21"),
                versionOutput = "openjdk version \"21.0.5\" 2024-10-15\nOpenJDK Runtime Environment Temurin-21.0.5+11",
                releaseText = "IMPLEMENTOR=\"Eclipse Adoptium\"\nJAVA_VERSION=\"21.0.5\"\n",
            )
            val (c3, o3) = runWith(java21.path)
            assertNotEquals(0, c3, o3)
            assertTrue(o3.contains("Java 17"), o3)
            assertFalse(gradleMarker.exists())

            // 4. Temurin 17 with /opt/homebrew/ dylib link
            File(bin, "otool").apply {
                writeText("#!/bin/sh\necho \"\$2:\"\necho \"\t/opt/homebrew/lib/libfoo.dylib (compatibility version 1.0.0)\"\n")
                setExecutable(true)
            }
            val badDylib = makeFakeJdk(File(tmp, "temurin-bad-dylib"))
            val (c4, o4) = runWith(badDylib.path)
            assertNotEquals(0, c4, o4)
            assertTrue(o4.contains("/opt/homebrew/"), o4)
            assertFalse(gradleMarker.exists())
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test fun preservesExplicitAndroidHomeAndRejectsMissingSdk() {
        if (System.getProperty("os.name").orEmpty().startsWith("Windows")) return
        val tmp = Files.createTempDirectory("ks-beam-android-home-").toFile()
        try {
            val repo = File(tmp, "repo").apply { mkdirs() }
            val script = copyBuildScript(repo)
            val bin = File(tmp, "bin").apply { mkdirs() }
            val fakeHome = File(tmp, "home").apply { mkdirs() }
            val jdk = makeFakeJdk(File(tmp, "temurin-17.jdk/Contents/Home"))
            val customSdk = File(tmp, "custom-sdk").apply { mkdirs() }
            val argsLog = File(tmp, "gradle-args.txt")
            File(repo, "gradlew").apply {
                writeText("#!/bin/sh\necho \"ANDROID_HOME=\${ANDROID_HOME}\" > \"${argsLog.path}\"\necho \"ANDROID_SDK_ROOT=\${ANDROID_SDK_ROOT}\" >> \"${argsLog.path}\"\nexit 0\n")
                setExecutable(true)
            }
            File(bin, "otool").apply {
                writeText("#!/bin/sh\necho \"\$2:\"\necho \"\t/usr/lib/libSystem.B.dylib (compatibility version 1.0.0)\"\n")
                setExecutable(true)
            }

            // Explicit valid ANDROID_HOME is preserved.
            val pbOk = ProcessBuilder("sh", script.path, ":desktop:mac:createReleaseDistributable", "1.9.1", "prod")
            pbOk.environment()["HOME"] = fakeHome.path
            pbOk.environment()["KS_TEMURIN_17_HOME"] = jdk.path
            pbOk.environment()["ANDROID_HOME"] = customSdk.path
            pbOk.environment().remove("ANDROID_SDK_ROOT")
            pbOk.environment()["PATH"] = "${bin.path}:${System.getenv("PATH")}"
            pbOk.redirectErrorStream(true)
            val procOk = pbOk.start()
            val outOk = procOk.inputStream.bufferedReader().readText()
            assertEquals(0, procOk.waitFor(), outOk)
            val logged = argsLog.readText()
            assertTrue(logged.contains("ANDROID_HOME=${customSdk.path}"), logged)
            assertTrue(logged.contains("ANDROID_SDK_ROOT=${customSdk.path}"), logged)

            // Nonexistent explicit ANDROID_HOME is rejected before Gradle runs.
            argsLog.delete()
            val pbBad = ProcessBuilder("sh", script.path, ":desktop:mac:createReleaseDistributable", "1.9.1", "prod")
            pbBad.environment()["HOME"] = fakeHome.path
            pbBad.environment()["KS_TEMURIN_17_HOME"] = jdk.path
            pbBad.environment()["ANDROID_HOME"] = File(tmp, "missing-sdk").path
            pbBad.environment()["PATH"] = "${bin.path}:${System.getenv("PATH")}"
            pbBad.redirectErrorStream(true)
            val procBad = pbBad.start()
            val outBad = procBad.inputStream.bufferedReader().readText()
            assertNotEquals(0, procBad.waitFor(), outBad)
            assertTrue(outBad.contains("Android SDK not found"), outBad)
            assertFalse(argsLog.exists())
        } finally {
            tmp.deleteRecursively()
        }
    }
}
