import org.gradle.process.ExecOperations
import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import javax.inject.Inject

// macOS entry point and packaging (.dmg). Builds a dmg only on a Mac.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.compose.multiplatform)
}

kotlin { jvmToolchain(17) }

dependencies {
    implementation(project(":shared"))
    implementation(compose.desktop.currentOs)
    implementation(libs.jna)
    implementation(libs.compose.resources) // the menu bar's text, from the shared language files
    testImplementation(kotlin("test"))
}

// ---- "Show on the TV": the app's own native library (src/main/native), built with Apple's clang ------
// Apple silicon only, like the app. Elsewhere (CI on Linux) nothing is built and the feature is off.
abstract class LiveLibraryTask @Inject constructor(private val exec: ExecOperations) : DefaultTask() {
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE) abstract val sources: ConfigurableFileCollection
    @get:Input abstract val appleSilicon: Property<Boolean>
    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction fun build() {
        val dir = File(outputDir.get().asFile, "macos-arm64").apply { mkdirs() }
        if (!appleSilicon.get()) return
        val frameworks = listOf("AppKit", "Foundation", "CoreGraphics", "CoreMedia", "CoreVideo", "ImageIO", "ScreenCaptureKit", "VideoToolbox")
        val out = File(dir, "libkslive.dylib").path
        // The linker signs it (Apple silicon runs only signed code); packaging signs it again with the app.
        exec.exec {
            commandLine(
                listOf("xcrun", "clang", "-dynamiclib", "-fobjc-arc", "-O2", "-Wall", "-Werror", "-fvisibility=hidden",
                    "-arch", "arm64", "-mmacosx-version-min=14.0", "-install_name", "@rpath/libkslive.dylib", "-Wl,-dead_strip,-dead_strip_dylibs,-x") +
                    sources.files.filter { it.extension == "m" }.map { it.path }.sorted() +
                    frameworks.flatMap { listOf("-framework", it) } + listOf("-o", out),
            )
        }
    }
}
val onAppleSilicon = System.getProperty("os.name").startsWith("Mac") && System.getProperty("os.arch") == "aarch64"
val liveLibrary by tasks.registering(LiveLibraryTask::class) {
    description = "Builds libkslive.dylib, the screen capture of \"Show on the TV\"."
    sources.from(fileTree("src/main/native"))
    appleSilicon.set(onAppleSilicon)
    outputDir.set(layout.buildDirectory.dir("live/app"))
}
abstract class SyncMacLibraryTask @Inject constructor(private val exec: ExecOperations) : DefaultTask() {
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) abstract val crateDir: DirectoryProperty
    @get:Input abstract val appleSilicon: Property<Boolean>
    @get:Internal abstract val targetDir: DirectoryProperty
    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction fun build() {
        val dir = File(outputDir.get().asFile, "macos-arm64").apply { mkdirs() }
        if (!appleSilicon.get()) return
        val cargo = File(System.getProperty("user.home"), ".cargo/bin/cargo").let { if (it.isFile) it.path else "cargo" }
        exec.exec {
            workingDir = crateDir.get().asFile
            environment("CARGO_TARGET_DIR", targetDir.get().asFile.path)
            commandLine(cargo, "build", "--release", "--locked", "--target", "aarch64-apple-darwin")
        }
        val out = File(dir, "libks_sync.dylib")
        File(targetDir.get().asFile, "aarch64-apple-darwin/release/libks_sync.dylib").copyTo(out, overwrite = true)
        exec.exec { commandLine("install_name_tool", "-id", "@rpath/libks_sync.dylib", out.path) }
    }
}
val syncMacLibrary by tasks.registering(SyncMacLibraryTask::class) {
    description = "Builds libks_sync.dylib (J-PAKE pairing) for macOS arm64."
    crateDir.set(rootProject.layout.projectDirectory.dir("ks-utility/rust/ks-sync"))
    appleSilicon.set(onAppleSilicon)
    targetDir.set(rootProject.layout.buildDirectory.dir("cargo/ks-sync"))
    outputDir.set(layout.buildDirectory.dir("sync/app"))
    mustRunAfter(":shared:syncHostLibrary")
}
val appNativeResources by tasks.registering(Sync::class) {
    from(liveLibrary)
    from(syncMacLibrary)
    into(layout.buildDirectory.dir("appResources"))
}
// The same library plus made-up pictures and a decoder; never in the app.
val liveTestLibrary by tasks.registering(LiveLibraryTask::class) {
    description = "Builds libkslive.dylib with the functions the tests need."
    sources.from(fileTree("src/main/native"), fileTree("src/test/native"))
    appleSilicon.set(onAppleSilicon)
    outputDir.set(layout.buildDirectory.dir("live/test"))
}
tasks.test {
    dependsOn(liveTestLibrary, syncMacLibrary)
    systemProperty("compose.application.resources.dir", layout.buildDirectory.dir("live/test/macos-arm64").get().asFile.path)
    systemProperty("ks.sync.lib", layout.buildDirectory.file("sync/app/macos-arm64/libks_sync.dylib").get().asFile.path)
}
// For aiDevTest/live-try.sh, which starts Java itself.
tasks.register("liveTryClasspath") {
    description = "Builds what the DEV command live-try.sh runs."
    dependsOn(liveTestLibrary, tasks.testClasses)
    val classpath: FileCollection = sourceSets.test.get().runtimeClasspath
    val file = layout.buildDirectory.file("live/try.classpath")
    inputs.files(classpath)
    outputs.file(file)
    doLast { file.get().asFile.writeText(classpath.asPath) }
}

// jpackage needs MAJOR >= 1; untagged development builds package as 1.0.0.
val versionName = (rootProject.extra["appVersionName"] as String).substringBefore('-')
val installerVersion = versionName.takeIf { (it.substringBefore('.').toIntOrNull() ?: 0) >= 1 } ?: "1.0.0"

// A DEV app (-PksVariant=dev) has its own name, id and settings and stands beside the released one.
// It is made with createDistributable: shared/build.gradle.kts refuses every release task with that switch.
val devVariant = providers.gradleProperty("ksVariant").orNull?.trim() == "dev"
val macAppName = if (devVariant) "Kiran Beam DEV" else "Kiran Beam"
val macBundleId = if (devVariant) "com.ks.beam.dev" else "com.ks.beam"
// ---- Mac signing with the suite's own certificate (D52, preserves Screen Recording grants) --------
// Reads KS_MAC_IDENTITY (certificate SHA-1) or "-" for ad hoc DEV builds. Set KS_MAC_REQUIRE_CERT=true
// to refuse ad hoc signing on release builds.
val signMacApp by tasks.registering(Exec::class) {
    description = "Signs the built Mac app bundle with the suite certificate and JVM hardened-runtime entitlements."
    dependsOn("createReleaseDistributable")
    val appBundle = layout.buildDirectory.dir("compose/binaries/main-release/app/$macAppName.app")
    val signScript = rootProject.file("scripts/mac/sign-app.sh")
    val verifyScript = rootProject.file("scripts/mac/verify-signed.sh")
    val entitlements = rootProject.file("scripts/mac/entitlements.plist")
    val identity = providers.environmentVariable("KS_MAC_IDENTITY").orElse("-")
    val requireCert = providers.environmentVariable("KS_MAC_REQUIRE_CERT").orElse("")
    doFirst {
        val id = identity.get().trim().ifEmpty { "-" }
        if (requireCert.get() == "true" && id == "-") {
            throw GradleException("KS_MAC_REQUIRE_CERT=true requires KS_MAC_IDENTITY to be set to the suite certificate SHA-1.")
        }
    }
    commandLine(
        "sh", "-c",
        """set -eu; id="${'$'}{KS_MAC_IDENTITY:--}"; sh "${signScript.path}" "${appBundle.get().asFile.path}" "${'$'}id" "${entitlements.path}"; sh "${verifyScript.path}" "${appBundle.get().asFile.path}" "${'$'}id" """,
    )
}
val packageSignedDmg by tasks.registering(Exec::class) {
    description = "Packages the signed Mac app bundle into a compressed DMG."
    dependsOn(signMacApp)
    val appBundle = layout.buildDirectory.dir("compose/binaries/main-release/app/$macAppName.app")
    val dmgOut = layout.buildDirectory.file("compose/binaries/main-release/dmg/ks-beam-v$installerVersion-macos-arm64.dmg")
    val dmgScript = rootProject.file("scripts/mac/make-dmg.sh")
    doFirst { dmgOut.get().asFile.parentFile.mkdirs() }
    commandLine("sh", dmgScript.path, appBundle.get().asFile.path, dmgOut.get().asFile.path)
}

// For the check that a release keeps its id: ./gradlew -q :desktop:mac:printMacIdentity
tasks.register("printMacIdentity") {
    val identity = "$macBundleId | $macAppName | $installerVersion"
    doLast { println(identity) }
}

compose.desktop {
    application {
        mainClass = "com.ks.beam.mac.MainKt"
        // The running version for the updater (ks.beam.version); 0.0.0 from source never checks by itself.
        jvmArgs(
            "-Dks.beam.version=$versionName",
            "-XX:+UseG1GC",
            "-Xms64m",
            "-Xmx512m",
            "-XX:MinHeapFreeRatio=20",
            "-XX:MaxHeapFreeRatio=40",
        )
        nativeDistributions {
            targetFormats(TargetFormat.Dmg)
            packageName = macAppName
            packageVersion = installerVersion // not "packageVersion = packageVersion": that names this block's own, unset property
            description = "Kiran Beam: cast to TVs and projectors"
            vendor = "KS Labs"
            appResourcesRootDir.set(appNativeResources.map { layout.buildDirectory.dir("appResources").get() })
            // jdk.crypto.ec: the secure connection to GitHub needs it; named so it cannot go missing (BM-013).
            modules("java.prefs", "java.desktop", "java.xml", "jdk.unsupported", "jdk.crypto.ec")
            macOS {
                // KS Beam's own icon for the .app, the .dmg and the Dock (never the Kotlin logo).
                iconFile.set(project.file("icon.icns"))
                bundleID = macBundleId
                appCategory = "public.app-category.utilities"
                // macOS 15+ asks before an app reaches the local network; this is the reason shown.
                // The document types put KS Beam in Finder's "Open With" for the formats it casts, as
                // an alternative only (LSHandlerRank Alternate): it never becomes the default app.
                infoPlist {
                    extraKeysRawXml = """
                        <key>NSLocalNetworkUsageDescription</key>
                        <string>Kiran Beam finds TVs and projectors on your network and sends them the file you choose.</string>
                        <key>NSScreenCaptureUsageDescription</key>
                        <string>Kiran Beam shows the window or screen you choose on your TV. It reads the screen only while you show it.</string>
                        <key>CFBundleDocumentTypes</key>
                        <array>
                        <dict>
                            <key>CFBundleTypeName</key><string>Video</string>
                            <key>CFBundleTypeRole</key><string>Viewer</string>
                            <key>LSHandlerRank</key><string>Alternate</string>
                            <key>CFBundleTypeExtensions</key><array><string>mp4</string><string>m4v</string><string>mkv</string><string>webm</string><string>mov</string><string>avi</string><string>ts</string></array>
                        </dict>
                        <dict>
                            <key>CFBundleTypeName</key><string>Audio</string>
                            <key>CFBundleTypeRole</key><string>Viewer</string>
                            <key>LSHandlerRank</key><string>Alternate</string>
                            <key>CFBundleTypeExtensions</key><array><string>mp3</string><string>m4a</string><string>aac</string><string>flac</string><string>wav</string><string>ogg</string></array>
                        </dict>
                        <dict>
                            <key>CFBundleTypeName</key><string>Photo</string>
                            <key>CFBundleTypeRole</key><string>Viewer</string>
                            <key>LSHandlerRank</key><string>Alternate</string>
                            <key>CFBundleTypeExtensions</key><array><string>jpg</string><string>jpeg</string><string>png</string><string>gif</string><string>webp</string></array>
                        </dict>
                        </array>
                    """.trimIndent()
                }
            }
        }
        // ProGuard removes the unused parts of Compose, Kotlin and the other libraries (shrink only).
        buildTypes.release.proguard {
            isEnabled.set(true)
            configurationFiles.from(rootProject.file("desktop-rules.pro"))
        }
    }
}

// Temurin 25 for the bundled Mac runtime (hardware AES/SHA on Apple silicon) and CDS archive.
apply(from = rootProject.file("ks-utility/kotlin/desktop/mac-runtime.gradle.kts"))
apply(from = rootProject.file("ks-utility/kotlin/desktop/class-sharing.gradle.kts"))
