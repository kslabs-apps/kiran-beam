import org.gradle.process.ExecOperations
import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import javax.inject.Inject

// Windows entry point and packaging (.msi). Builds an msi only on Windows (CI).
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
    testImplementation(kotlin("test"))
}

// ---- "Show on the TV": the app's own native library (src/main/native), built with Visual Studio's C++ ------
// On Windows only. Elsewhere (CI on Linux, a Mac) nothing is built and the feature is off.
abstract class LiveLibraryTask @Inject constructor(private val exec: ExecOperations) : DefaultTask() {
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) abstract val sources: DirectoryProperty
    @get:Input abstract val onWindows: Property<Boolean>
    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction fun build() {
        val dir = File(outputDir.get().asFile, "windows-x64").apply { mkdirs() }
        if (!onWindows.get()) return
        exec.exec { commandLine("cmd", "/c", File(sources.get().asFile, "build.cmd").path, dir.path) }
    }
}
val liveLibrary by tasks.registering(LiveLibraryTask::class) {
    description = "Builds kslive.dll, the screen capture of \"Show on the TV\"."
    sources.set(layout.projectDirectory.dir("src/main/native"))
    onWindows.set(System.getProperty("os.name").startsWith("Windows"))
    outputDir.set(layout.buildDirectory.dir("live/app"))
}
abstract class SyncWindowsLibraryTask @Inject constructor(private val exec: ExecOperations) : DefaultTask() {
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) abstract val crateDir: DirectoryProperty
    @get:Input abstract val onWindows: Property<Boolean>
    @get:Internal abstract val targetDir: DirectoryProperty
    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction fun build() {
        val dir = File(outputDir.get().asFile, "windows-x64").apply { mkdirs() }
        if (!onWindows.get()) return
        val home = System.getenv("USERPROFILE") ?: System.getProperty("user.home")
        val cargo = File(home, ".cargo/bin/cargo.exe").let { if (it.isFile) it.path else "cargo" }
        exec.exec {
            workingDir = crateDir.get().asFile
            environment("CARGO_TARGET_DIR", targetDir.get().asFile.path)
            environment("PATH", "$home\\.cargo\\bin;${System.getenv("PATH").orEmpty()}")
            commandLine(cargo, "build", "--release", "--locked", "--target", "x86_64-pc-windows-msvc")
        }
        File(targetDir.get().asFile, "x86_64-pc-windows-msvc/release/ks_sync.dll")
            .copyTo(File(dir, "ks_sync.dll"), overwrite = true)
    }
}
val syncWindowsLibrary by tasks.registering(SyncWindowsLibraryTask::class) {
    description = "Builds ks_sync.dll (J-PAKE pairing) for Windows x64."
    crateDir.set(rootProject.layout.projectDirectory.dir("ks-utility/rust/ks-sync"))
    onWindows.set(System.getProperty("os.name").startsWith("Windows"))
    targetDir.set(rootProject.layout.buildDirectory.dir("cargo/ks-sync"))
    outputDir.set(layout.buildDirectory.dir("sync/app"))
    mustRunAfter(":shared:syncHostLibrary")
}
val appNativeResources by tasks.registering(Sync::class) {
    from(liveLibrary)
    from(syncWindowsLibrary)
    into(layout.buildDirectory.dir("appResources"))
}

// jpackage needs MAJOR >= 1; untagged development builds package as 1.0.0.
val versionName = (rootProject.extra["appVersionName"] as String).substringBefore('-')
val installerVersion = versionName.takeIf { (it.substringBefore('.').toIntOrNull() ?: 0) >= 1 } ?: "1.0.0"

// A DEV app (-PksVariant=dev) has its own name, Start menu group, UpgradeCode, instance key, and settings
// so its MSI installs strictly beside the released app; shared/build.gradle.kts still refuses every release task.
val devVariant = providers.gradleProperty("ksVariant").orNull?.trim() == "dev"
val windowsAppName = if (devVariant) "Kiran Beam DEV" else "Kiran Beam"
val windowsMenuGroup = if (devVariant) "KS-Suite DEV" else "KS-Suite"
val windowsUpgradeUuid = if (devVariant) "2f4a7c91-6e3b-4d8a-9c52-7b1e3f8a4d60" else "98224424-ed1e-4649-bd85-390c159d53c9"

compose.desktop {
    application {
        mainClass = "com.ks.beam.windows.MainKt"
        // The running version for the updater (ks.beam.version); 0.0.0 from source never checks by itself.
        jvmArgs(
            "-Dks.beam.version=$versionName",
            "-Dks.beam.instance=${if (devVariant) "com/ks/beam-dev/instance" else "com/ks/beam/instance"}",
            "-XX:+UseG1GC",
            "-Xms64m",
            "-Xmx512m",
            "-XX:MinHeapFreeRatio=20",
            "-XX:MaxHeapFreeRatio=40",
        )
        nativeDistributions {
            targetFormats(TargetFormat.Msi)
            packageName = windowsAppName
            appResourcesRootDir.set(appNativeResources.map { layout.buildDirectory.dir("appResources").get() })
            packageVersion = installerVersion // not "packageVersion = packageVersion": that names this block's own, unset property
            description = "Kiran Beam: cast to TVs and projectors"
            vendor = "KS Labs"
            // jdk.accessibility: the Java Access Bridge, so Narrator and NVDA can read the window.
            // jdk.crypto.ec: the secure connection to GitHub needs it; named so it cannot go missing (BM-013).
            modules("java.prefs", "java.desktop", "java.xml", "jdk.unsupported", "jdk.crypto.ec", "jdk.accessibility")
            windows {
                // KS Beam's own icon for the .exe, the installer, the Start menu and the taskbar.
                iconFile.set(project.file("icon.ico"))
                menu = true
                menuGroup = windowsMenuGroup
                // No admin prompt (the owner's choice: no firewall rule at install; the app explains
                // Windows' own prompt). No file associations: they would make KS Beam the default
                // app for videos and photos; drag a file onto the window instead.
                perUserInstall = true
                shortcut = true
                dirChooser = true
                // Fixed for the life of each variant, so new versions upgrade in place and DEV never touches prod.
                upgradeUuid = windowsUpgradeUuid
            }
        }
        // ProGuard removes the unused parts of Compose, Kotlin and the other libraries (shrink only).
        buildTypes.release.proguard {
            isEnabled.set(true)
            configurationFiles.from(rootProject.file("desktop-rules.pro"))
        }
    }
}
