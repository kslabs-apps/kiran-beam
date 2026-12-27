// Plugins are declared once here and applied in the modules that use them.
plugins {
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.compose.multiplatform) apply false
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.android.kmp.library) apply false
}
// ---- Versioning (never hardcoded) ----------------------------------------------------------------
// Priority: -PversionName / -PversionCode (the release workflow passes them from the tag), then the
// latest git tag, then a development fallback. The modules read these two extras.
fun git(vararg args: String): String? = runCatching {
    val result = providers.exec {
        commandLine("git", *args)
        isIgnoreExitValue = true
    }
    if (result.result.get().exitValue == 0) result.standardOutput.asText.get().trim().ifEmpty { null } else null
}.getOrNull()

val appVersionName: String =
    providers.gradleProperty("versionName").orNull
        // The latest tag, plain (v1.2.0) or with a platform (mac-v1.2.1): the number after the v.
        ?: git("describe", "--tags", "--abbrev=0")?.let { Regex("""v(\d+\.\d+\.\d+)$""").find(it)?.groupValues?.get(1) }
        ?: "0.0.0" // A build from source: no version, so it never checks for updates by itself.

val appVersionCode: Int =
    providers.gradleProperty("versionCode").orNull?.toIntOrNull()
        ?: git("rev-list", "--count", "HEAD")?.toIntOrNull()
        ?: 1

extra["appVersionName"] = appVersionName
extra["appVersionCode"] = appVersionCode

// ---- The two Android apps: phone (mobile/android) and Google TV (tv/google-tv) ---------------------
// Separate APKs and AABs with the same package name, version and keystore: the phone app is the
// sender and the TV app the receiver, and each updates over itself. Google Play needs a different
// versionCode for every bundle of one app: the TV app adds TV_CODE_OFFSET, which also stops the
// phone build from being installed over the TV build (a lower code). specs/versioning-signing.md
// in the KS-Suite workspace.
val TV_CODE_OFFSET = 1_000_000_000
val keystoreProperties = java.util.Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.exists()) file.inputStream().use(::load)
}

// Blank counts as missing: GitHub Actions passes an unset secret as an empty string.
fun signingValue(env: String, key: String): String? =
    providers.environmentVariable(env).orNull?.takeIf { it.isNotBlank() }
        ?: keystoreProperties.getProperty(key)?.takeIf { it.isNotBlank() }

val androidCompileSdk = libs.versions.androidCompileSdk.get().toInt()
val androidMinSdk = libs.versions.androidMinSdk.get().toInt()
val androidTargetSdk = libs.versions.androidTargetSdk.get().toInt()

val ksVariant: String = providers.gradleProperty("ksVariant").orNull?.trim().orEmpty()
val isDevVariant: Boolean = ksVariant == "dev"
if (ksVariant.isNotEmpty() && !isDevVariant && ksVariant != "prod") {
    throw GradleException("Unsupported -PksVariant='$ksVariant' (expected 'dev' or 'prod').")
}

// ---- ks-sync native libraries for Android (arm64-v8a + armeabi-v7a for 32-bit Google TV) ---------
abstract class SyncAndroidLibrariesTask @javax.inject.Inject constructor(
    private val exec: org.gradle.process.ExecOperations,
) : DefaultTask() {
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) abstract val crateDir: DirectoryProperty
    @get:Input abstract val sdkDirPath: Property<String>
    @get:Input abstract val ndkHomeEnv: Property<String>
    @get:OutputDirectory abstract val targetDir: DirectoryProperty
    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction fun build() {
        val ndkDir = resolveNdk()
        val hostTag = listOf("darwin-x86_64", "darwin-arm64", "linux-x86_64", "windows-x86_64")
            .firstOrNull { File(ndkDir, "toolchains/llvm/prebuilt/$it/bin").isDirectory }
            ?: throw GradleException("No LLVM prebuilt toolchain found under NDK: $ndkDir")
        val bin = File(ndkDir, "toolchains/llvm/prebuilt/$hostTag/bin")
        val isWin = System.getProperty("os.name").orEmpty().startsWith("Windows")
        val ext = if (isWin) ".cmd" else ""
        val ar = File(bin, if (isWin) "llvm-ar.exe" else "llvm-ar")
        val cargo = File(System.getProperty("user.home"), if (isWin) ".cargo/bin/cargo.exe" else ".cargo/bin/cargo")
            .let { if (it.isFile) it.path else "cargo" }
        val abis = listOf(
            Triple("aarch64-linux-android", "arm64-v8a", "aarch64-linux-android26-clang$ext"),
            Triple("armv7-linux-androideabi", "armeabi-v7a", "armv7a-linux-androideabi26-clang$ext"),
        )
        for ((triple, abi, clangName) in abis) {
            val cc = File(bin, clangName).absolutePath
            val envPrefix = triple.uppercase().replace('-', '_')
            val ccKey = "CC_${triple.replace('-', '_')}"
            val arKey = "AR_${triple.replace('-', '_')}"
            exec.exec {
                workingDir = crateDir.get().asFile
                environment("CARGO_TARGET_DIR", targetDir.get().asFile.path)
                environment("PATH", "${bin.absolutePath}${File.pathSeparator}${System.getenv("PATH").orEmpty()}")
                environment(ccKey, cc)
                environment(arKey, ar.absolutePath)
                environment("CARGO_TARGET_${envPrefix}_LINKER", cc)
                environment("CARGO_TARGET_${envPrefix}_AR", ar.absolutePath)
                environment("RUSTFLAGS", "-C link-arg=-Wl,-z,max-page-size=16384")
                commandLine(cargo, "build", "--release", "--locked", "--target", triple)
            }
            val dest = File(outputDir.get().asFile, "$abi/libks_sync.so")
            dest.parentFile.mkdirs()
            File(targetDir.get().asFile, "$triple/release/libks_sync.so").copyTo(dest, overwrite = true)
        }
    }

    private fun resolveNdk(): File {
        val env = ndkHomeEnv.get()
        if (env.isNotBlank() && File(env).isDirectory) return File(env)
        val sdk = sdkDirPath.get()
        if (sdk.isNotBlank()) {
            val ndkRoot = File(sdk, "ndk")
            val latest = ndkRoot.listFiles()?.filter { it.isDirectory }?.maxByOrNull { it.name }
            if (latest != null) return latest
        }
        throw GradleException("Android NDK not found. Set ANDROID_NDK_HOME or install an NDK under the Android SDK.")
    }
}

val detectedSdkDir: String = run {
    val lp = rootProject.file("local.properties")
    val fromProps = if (lp.isFile) java.util.Properties().apply { lp.inputStream().use(::load) }.getProperty("sdk.dir") else null
    providers.environmentVariable("ANDROID_HOME").orNull
        ?: providers.environmentVariable("ANDROID_SDK_ROOT").orNull
        ?: fromProps
        ?: "${System.getProperty("user.home")}/Library/Android/sdk"
}

val syncAndroidLibraries by tasks.registering(SyncAndroidLibrariesTask::class) {
    description = "Builds libks_sync.so for arm64-v8a and armeabi-v7a (32-bit Google TV)."
    crateDir.set(layout.projectDirectory.dir("ks-utility/rust/ks-sync"))
    sdkDirPath.set(detectedSdkDir)
    ndkHomeEnv.set(providers.environmentVariable("ANDROID_NDK_HOME").orElse(""))
    targetDir.set(layout.buildDirectory.dir("ks-sync-android-target"))
    outputDir.set(layout.buildDirectory.dir("sync/android/jniLibs"))
}

subprojects {
    plugins.withId("com.android.application") {
        val tv = path == ":tv:google-tv"
        extensions.configure<com.android.build.api.dsl.ApplicationExtension> {
            compileSdk = androidCompileSdk
            defaultConfig {
                applicationId = "com.ks.beam"
                minSdk = androidMinSdk
                targetSdk = androidTargetSdk
                versionCode = appVersionCode + if (tv) TV_CODE_OFFSET else 0
                versionName = appVersionName
            }
            val storeFilePath = signingValue("SIGNING_STORE_FILE", "storeFile")
            if (storeFilePath != null) {
                signingConfigs.create("release") {
                    storeFile = file(storeFilePath)
                    storePassword = signingValue("SIGNING_STORE_PASSWORD", "storePassword")
                    keyAlias = signingValue("SIGNING_KEY_ALIAS", "keyAlias")
                    keyPassword = signingValue("SIGNING_KEY_PASSWORD", "keyPassword")
                }
            }
            if (isDevVariant) {
                buildTypes.getByName("debug") {
                    applicationIdSuffix = ".dev"
                }
                sourceSets.getByName("debug").manifest.srcFile(rootProject.file("shared/src/androidDev/AndroidManifest.xml"))
            }
            // `-Pks.beam.r8debug=true` shrinks the debug build the same way, so emulator tests (which
            // need the debug-only test hooks) run the code R8 leaves in a release.
            if (providers.gradleProperty("ks.beam.r8debug").orNull == "true") {
                buildTypes.getByName("debug") {
                    isMinifyEnabled = true
                    isShrinkResources = true
                    proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), rootProject.file("android-rules.pro"))
                }
            }
            buildTypes.getByName("release") {
                // R8: removes unused code and resources, so each app ships only what it runs.
                isMinifyEnabled = true
                isShrinkResources = true
                proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), rootProject.file("android-rules.pro"))
                signingConfig = signingConfigs.findByName("release")
            }
            compileOptions {
                sourceCompatibility = JavaVersion.VERSION_17
                targetCompatibility = JavaVersion.VERSION_17
            }
            buildFeatures { compose = true }
            androidResources { localeFilters += listOf("en", "hi") }
            sourceSets.getByName("main").jniLibs.directories.add(rootProject.layout.buildDirectory.dir("sync/android/jniLibs").get().asFile.absolutePath)
        }
        tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(syncAndroidLibraries) }
        // Guard: release builds must never carry the ".dev" suffix or run with -PksVariant=dev.
        val guardProjectPath = path
        val releaseSuffix = extensions.getByType(com.android.build.api.dsl.ApplicationExtension::class.java)
            .buildTypes.getByName("release").applicationIdSuffix
        val defaultSuffix = extensions.getByType(com.android.build.api.dsl.ApplicationExtension::class.java)
            .defaultConfig.applicationIdSuffix
        if (defaultSuffix == ".dev" || releaseSuffix == ".dev") {
            throw GradleException(
                "Release guard failed in $guardProjectPath: applicationIdSuffix must never be '.dev' on defaultConfig or release."
            )
        }
        if (isDevVariant) {
            gradle.taskGraph.whenReady {
                val releaseTasks = allTasks.filter {
                    it.project.path == guardProjectPath && it.name.contains("release", ignoreCase = true)
                }
                if (releaseTasks.isNotEmpty()) {
                    throw GradleException(
                        "Release guard failed: refusing to run release task(s) ${releaseTasks.map { it.path }} with -PksVariant=dev."
                    )
                }
            }
        }
        extensions.configure<com.android.build.api.variant.ApplicationAndroidComponentsExtension> {
            onVariants { variant ->
                val expectedId = when {
                    variant.buildType == "release" -> "com.ks.beam"
                    variant.buildType == "debug" && isDevVariant -> "com.ks.beam.dev"
                    else -> "com.ks.beam"
                }
                val variantName = variant.name
                val actualId = variant.applicationId
                tasks.register("verify${variantName.replaceFirstChar { it.uppercase() }}ApplicationId") {
                    inputs.property("actualId", actualId)
                    inputs.property("expectedId", expectedId)
                    doLast {
                        val resolved = actualId.get()
                        if (resolved != expectedId) {
                            throw GradleException(
                                "ApplicationId guard failed for $guardProjectPath ($variantName): expected '$expectedId', got '$resolved'."
                            )
                        }
                        println("Verified $guardProjectPath ($variantName) applicationId = $resolved")
                    }
                }
            }
        }
        dependencies.add("implementation", project(":shared"))
    }
}
