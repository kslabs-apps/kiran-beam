import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Code used by two or more platforms. Every target is a JVM (desktop and Android), so the casting
// core and the interface live in jvmSharedMain; commonMain holds only the language files.
// desktopMain: macOS and Windows (window, file dialog, settings). androidMain: Android phones.
plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.android.kmp.library)
}

// ---- DEV-only code pairing of the live screen (specs/live.md, section 2) -------------------------
// A constant in the code, so nothing can turn it on at run time: true only with -PksVariant=dev, and
// no release task runs with that (the Android apps' own guard is in the root build.gradle.kts).
val devVariant = providers.gradleProperty("ksVariant").orNull?.trim() == "dev"
val liveBuild by tasks.registering {
    description = "Writes LiveBuild.kt: whether this is a DEV build."
    val out = layout.buildDirectory.dir("generated/liveBuild/kotlin")
    val dev = devVariant
    inputs.property("dev", dev)
    outputs.dir(out)
    doLast {
        val file = out.get().file("com/ks/beam/core/live/LiveBuild.kt").asFile
        file.parentFile.mkdirs()
        file.writeText("package com.ks.beam.core.live\n\n/** Made by Gradle: true only with -PksVariant=dev. */\ninternal object LiveBuild {\n    const val DEV = $dev\n    const val DEV_ONLY_CODE_PAIRING = DEV\n}\n")
    }
}
if (devVariant) {
    gradle.taskGraph.whenReady {
        val blocked = listOf("release", "packagedmg", "packagedistribution", "packageuberjar", "packagesigneddmg")
        val release = allTasks.filter {
            it.project.path.startsWith(":desktop") && blocked.any { word -> it.name.contains(word, ignoreCase = true) }
        }
        if (release.isNotEmpty()) throw GradleException("Refusing to run ${release.map { it.path }} with -PksVariant=dev.")
    }
}

kotlin {
    jvmToolchain(17)

    jvm("desktop") {
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
    }

    android {
        namespace = "com.ks.beam.shared"
        compileSdk = libs.versions.androidCompileSdk.get().toInt()
        minSdk = libs.versions.androidMinSdk.get().toInt()
        androidResources { enable = true }
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
    }

    sourceSets {
        commonMain.dependencies {
            implementation(libs.compose.runtime)
            implementation(libs.compose.foundation)
            implementation(libs.compose.ui)
            implementation(libs.compose.material3)
            implementation(libs.compose.resources)
            implementation(libs.kotlinx.coroutines.core)
        }
        val jvmSharedMain by creating {
            dependsOn(commonMain.get())
            kotlin.srcDir(liveBuild)
            // ks-utility's update decisions (versions, the right file, checksums): KS Beam's updater.
            dependencies {
                implementation(libs.ks.utility)
                implementation(libs.ks.utility.sync)
                api(libs.ks.utility.journal)
                api(libs.ks.utility.app.update.ui)
            }
        }
        val desktopMain by getting {
            dependsOn(jvmSharedMain)
            dependencies {
                implementation(libs.kotlinx.coroutines.swing)
                implementation(libs.jna) // the screen capture of "Show on the TV"
            }
        }
        val desktopTest by getting {
            dependencies {
                implementation(kotlin("test"))
                implementation(libs.kotlinx.coroutines.test)
                implementation(compose.desktop.currentOs) // draws the interface into pictures, without a window
            }
        }
        androidMain.get().dependsOn(jvmSharedMain)
        androidMain.dependencies {
            implementation(libs.kotlinx.coroutines.android)
            implementation(libs.androidx.core) // FileProvider: the downloaded update for the system installer
        }
    }
}

// ---- Interface text: ks-utility language files → Compose resources ------------------------------
// The app's en.json / hi.json and ks-utility's shared catalogue are converted to Android-style
// strings.xml, which Compose Multiplatform resources read on every platform. Needs Node 23.6+.
val langTool = rootProject.file("ks-utility/typescript/tools/lang.mjs")
val langDir = layout.projectDirectory.dir("src/commonMain/lang")
val sharedLangDir = rootProject.layout.projectDirectory.dir("ks-utility/lang/common")
val langResources = layout.buildDirectory.dir("generated/lang/composeResources")

val languageResources by tasks.registering(Exec::class) {
    description = "Converts the language files into Compose string resources."
    inputs.dir(langDir)
    inputs.dir(sharedLangDir)
    outputs.dir(langResources)
    val out = langResources.get().asFile
    // `compose`: escaped for Compose resources, which show Android's \' literally ("didn\'t").
    commandLine("node", langTool.path, "compose", langDir.asFile.path, "--out", out.path)
}

val checkLanguageFiles by tasks.registering(Exec::class) {
    description = "Checks the language files with the KS-Suite language-file check."
    inputs.dir(langDir)
    inputs.dir(sharedLangDir)
    commandLine("node", langTool.path, "check", langDir.asFile.path)
}

tasks.named("check") { dependsOn(checkLanguageFiles) }

compose.resources {
    publicResClass = true
    packageOfResClass = "com.ks.beam.resources"
    generateResClass = always
    customDirectory(
        sourceSetName = "commonMain",
        directoryProvider = languageResources.map { langResources.get() },
    )
}

// ---- ks-sync native library for desktop tests (built from ks-utility/rust/ks-sync) ---------------
abstract class KsSyncHostTask @javax.inject.Inject constructor(private val exec: org.gradle.process.ExecOperations) : DefaultTask() {
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) abstract val crateDir: DirectoryProperty
    @get:Internal abstract val targetDir: DirectoryProperty
    @get:OutputDirectory abstract val outputDir: DirectoryProperty
    @get:Input abstract val osName: Property<String>
    @get:Input abstract val osArch: Property<String>

    @TaskAction fun build() {
        val os = osName.get()
        val arch = osArch.get()
        val (triple, fileName) = when {
            os.startsWith("Mac") && (arch == "aarch64" || arch == "arm64") -> "aarch64-apple-darwin" to "libks_sync.dylib"
            os.startsWith("Windows") -> "x86_64-pc-windows-msvc" to "ks_sync.dll"
            else -> "x86_64-unknown-linux-gnu" to "libks_sync.so"
        }
        val cargo = if (os.startsWith("Windows")) {
            val home = System.getenv("USERPROFILE") ?: System.getProperty("user.home")
            val candidate = File(home, ".cargo/bin/cargo.exe")
            if (candidate.isFile) candidate.path else "cargo"
        } else {
            val candidate = File(System.getProperty("user.home"), ".cargo/bin/cargo")
            if (candidate.isFile) candidate.path else "cargo"
        }
        exec.exec {
            workingDir = crateDir.get().asFile
            environment("CARGO_TARGET_DIR", targetDir.get().asFile.path)
            commandLine(cargo, "build", "--release", "--locked", "--target", triple)
        }
        val built = File(targetDir.get().asFile, "$triple/release/$fileName")
        val out = outputDir.get().asFile.apply { mkdirs() }
        built.copyTo(File(out, fileName), overwrite = true)
    }
}

val syncHostLibrary by tasks.registering(KsSyncHostTask::class) {
    description = "Builds libks_sync for the host OS/arch so desktopTest exercises real J-PAKE pairing."
    crateDir.set(rootProject.layout.projectDirectory.dir("ks-utility/rust/ks-sync"))
    targetDir.set(rootProject.layout.buildDirectory.dir("cargo/ks-sync"))
    outputDir.set(layout.buildDirectory.dir("ks-sync/host"))
    osName.set(System.getProperty("os.name").orEmpty())
    osArch.set(System.getProperty("os.arch").orEmpty())
}

// The emulator cast test runs only when these point at a running receiver and a media file.
tasks.withType<Test>().configureEach {
    dependsOn(syncHostLibrary)
    val syncOut = syncHostLibrary.flatMap { it.outputDir }
    jvmArgumentProviders.add(CommandLineArgumentProvider {
        val os = System.getProperty("os.name").orEmpty()
        val fileName = if (os.startsWith("Windows")) "ks_sync.dll" else if (os.startsWith("Mac")) "libks_sync.dylib" else "libks_sync.so"
        listOf("-Dks.sync.lib=${File(syncOut.get().asFile, fileName).absolutePath}")
    })
    listOf("KS_BEAM_RENDERER", "KS_BEAM_MEDIA", "KS_BEAM_MEDIA_HOST", "KS_BEAM_HOLD_MS", "KS_BEAM_LIVE", "KS_BEAM_LIVE_CODE", "KS_BEAM_LIVE_RATE", "KS_BEAM_TS_OUT", "KS_BEAM_SHOTS").forEach { name ->
        providers.environmentVariable(name).orNull?.let { environment(name, it) }
    }
}
