import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("rust")
}

val tauriProperties = Properties().apply {
    val propFile = file("tauri.properties")
    if (propFile.exists()) {
        propFile.inputStream().use { load(it) }
    }
}

android {
    compileSdk = 36
    namespace = "org.astervia.pim_ui"
    defaultConfig {
        manifestPlaceholders["usesCleartextTraffic"] = "false"
        applicationId = "org.astervia.pim_ui"
        minSdk = 26
        targetSdk = 36
        versionCode = tauriProperties.getProperty("tauri.android.versionCode", "1").toInt()
        versionName = tauriProperties.getProperty("tauri.android.versionName", "1.0")
    }
    buildTypes {
        getByName("debug") {
            manifestPlaceholders["usesCleartextTraffic"] = "true"
            isDebuggable = true
            isJniDebuggable = true
            isMinifyEnabled = false
            packaging {                jniLibs.keepDebugSymbols.add("*/arm64-v8a/*.so")
                jniLibs.keepDebugSymbols.add("*/armeabi-v7a/*.so")
                jniLibs.keepDebugSymbols.add("*/x86/*.so")
                jniLibs.keepDebugSymbols.add("*/x86_64/*.so")
            }
        }
        getByName("release") {
            isMinifyEnabled = true
            proguardFiles(
                *fileTree(".") { include("**/*.pro") }
                    .plus(getDefaultProguardFile("proguard-android-optimize.txt"))
                    .toList().toTypedArray()
            )
        }
    }
    kotlinOptions {
        jvmTarget = "1.8"
    }
    buildFeatures {
        buildConfig = true
    }
}

rust {
    rootDirRel = "../../../"
}

// ---------------------------------------------------------------------------
// Kernel `pim-daemon` cdylib build.
//
// The Tauri-managed `rust` plugin above builds `pim_ui_lib` (the Tauri
// shell crate). The kernel daemon is a separate crate in the sibling
// `kernel/` checkout and Tauri does not know about it. We compile it
// here via `cargo +1.94.0 ndk` and copy `libpim_daemon.so` into
// jniLibs so `System.loadLibrary("pim_daemon")` in `PimDaemon.kt`
// resolves at runtime.
//
// Toolchain pin matches `kernel/CLAUDE.md` (`cargo +1.94.0`). Each
// per-arch task hooks into the matching `merge<Arch><Profile>JniLibFolders`
// the AGP build pipeline generates after `afterEvaluate`. We honor the
// same `targetList` project property the RustPlugin reads, so
// `cargo tauri android build --target aarch64` only triggers the arm64
// kernel build (matches Tauri-side filtering).
// ---------------------------------------------------------------------------
val kernelArchAbiTargetMap = linkedMapOf(
    "aarch64" to Triple("arm64", "arm64-v8a", "aarch64-linux-android"),
    "armv7" to Triple("arm", "armeabi-v7a", "armv7-linux-androideabi"),
    "i686" to Triple("x86", "x86", "i686-linux-android"),
    "x86_64" to Triple("x86_64", "x86_64", "x86_64-linux-android"),
)

afterEvaluate {
    val kernelDir = file("../../../../../kernel")
    val requestedTargets = (findProperty("targetList") as? String)
        ?.split(',')
        ?: kernelArchAbiTargetMap.keys.toList()
    for (profile in listOf("debug", "release")) {
        val profileCap = profile.replaceFirstChar { it.uppercase() }
        for (rustTarget in requestedTargets) {
            val triple = kernelArchAbiTargetMap[rustTarget] ?: continue
            val (archKey, abi, target) = triple
            val archCap = archKey.replaceFirstChar { it.uppercase() }
            val taskName = "buildKernelDaemon$archCap$profileCap"
            val daemonTask = tasks.maybeCreate(taskName, Exec::class.java).apply {
                group = "kernel"
                description = "Build pim-daemon cdylib for $abi ($profile)"
                workingDir(kernelDir)
                executable("cargo")
                // Always build the kernel daemon in release mode — debug
                // builds produce a ~120 MB cdylib that dwarfs the rest of
                // the APK. We don't gain much from a debug daemon on a
                // phone (no in-IDE breakpoints), so trade build time for
                // size + a stripped binary.
                val cargoArgs = mutableListOf(
                    "+1.94.0", "ndk",
                    "--target", target,
                    "build", "-p", "pim-daemon", "--lib", "--release",
                )
                args(cargoArgs)
                doLast {
                    val src = file("${kernelDir}/target/$target/release/libpim_daemon.so")
                    val destDir = file("src/main/jniLibs/$abi")
                    destDir.mkdirs()
                    val dest = file("${destDir}/libpim_daemon.so")
                    if (dest.exists()) dest.delete()
                    src.copyTo(dest, overwrite = true)
                }
            }
            tasks.findByName("merge$archCap${profileCap}JniLibFolders")
                ?.dependsOn(daemonTask)
            tasks.findByName("mergeUniversal${profileCap}JniLibFolders")
                ?.dependsOn(daemonTask)
        }
    }
}

dependencies {
    implementation("androidx.webkit:webkit:1.14.0")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("androidx.activity:activity-ktx:1.10.1")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.lifecycle:lifecycle-process:2.10.0")
    testImplementation("junit:junit:4.13.2")
    // The AGP-bundled `org.json` is stubs-only on the JVM unit-test
    // classpath (every call throws "method not mocked"), but the
    // RFCOMM Hello parser uses `org.json.JSONObject`. Pull the real
    // Maven artifact for `test/` only — `androidTest/` already gets
    // the framework copy. Matches the standard AOSP test setup.
    testImplementation("org.json:json:20240303")
    androidTestImplementation("androidx.test.ext:junit:1.1.4")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.5.0")
}

apply(from = "tauri.build.gradle.kts")