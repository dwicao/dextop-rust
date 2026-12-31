import com.android.build.api.dsl.ApplicationExtension

plugins {
    alias(libs.plugins.android.application)
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

configure<ApplicationExtension> {
    namespace = "com.dextop.rust"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        applicationId = "com.dextop.rust"
        minSdk {
            version = release(26)
        }
        targetSdk {
            version = release(37)
        }
        versionCode = 61
        versionName = "1.24.10"

        val geckoVersion = libs.versions.geckoview.get()
        val firefoxVersion = "${geckoVersion.substringBefore('.')}.0"
        buildConfigField("String", "GECKOVIEW_VERSION", "\"$geckoVersion\"")
        buildConfigField("String", "FIREFOX_VERSION", "\"$firefoxVersion\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs {
        create("testkey") {
            storeFile = rootProject.file("keystore/testkey.p12")
            storeType = "PKCS12"
            storePassword = "android"
            keyAlias = "testkey"
            keyPassword = "android"
            // minSdk 26 (>= API 24) makes JAR/V1 signing dead weight (~170 KiB of META-INF). V2+V3 remain.
            enableV1Signing = false
            enableV2Signing = true
            enableV3Signing = true
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("testkey")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            signingConfig = signingConfigs.getByName("testkey")
            isMinifyEnabled = false
        }
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.google.material)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.recyclerview)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.profileinstaller)
    implementation(libs.androidx.documentfile)
    implementation(libs.androidx.media)
    implementation(libs.mozilla.geckoview)

    testImplementation(libs.junit)
    testImplementation(libs.org.json)
}

// ---------------------------------------------------------------------------
// Rust core (rust/dextop-core) build wiring.
//
// * Unit tests run on the host JVM and load the host-built
//   libdextop_core.so via java.library.path, so Kotlin tests exercise the
//   real Rust implementations through the JNI bridge.
// * APK builds compile the release cdylib for aarch64-linux-android and
//   copy it into src/main/jniLibs/arm64-v8a before native-lib merging.
// When cargo (or the NDK) is not installed, stub tasks are registered
// under the same names instead: the APK then builds without the Rust core
// and RustCore.available stays false at runtime. Registration-time
// branching (no onlyIf lambdas) keeps the build configuration-cache safe.
// CI installs a Rust toolchain — see .github/workflows/build.yml.
// ---------------------------------------------------------------------------

val rustCoreDir = rootProject.file("rust/dextop-core")
val rustHostTargetDir = rootProject.file("build/rust-host")
val rustAndroidTargetDir = rootProject.file("build/rust-android")

fun findCargoExecutable(): File? {
    val cargoHome = providers.environmentVariable("CARGO_HOME").orNull?.takeIf { it.isNotBlank() }
        ?: "${providers.systemProperty("user.home").orNull.orEmpty()}/.cargo"
    val direct = File(cargoHome, "bin/cargo")
    if (direct.exists()) return direct
    val pathEnv = providers.environmentVariable("PATH").orNull.orEmpty()
    for (dir in pathEnv.split(File.pathSeparator)) {
        if (dir.isBlank()) continue
        val candidate = File(dir, "cargo")
        if (candidate.exists()) return candidate
    }
    return null
}

fun findNdkDir(): File? {
    providers.environmentVariable("ANDROID_NDK_HOME").orNull?.takeIf { it.isNotBlank() }?.let { return File(it) }
    val localProps = rootProject.layout.projectDirectory.file("local.properties")
    val sdkDirFromProps = providers.fileContents(localProps).asText.orNull
        ?.lineSequence()
        ?.firstOrNull { it.startsWith("sdk.dir=") }
        ?.removePrefix("sdk.dir=")
        ?.trim()
    val roots = listOfNotNull(
        providers.environmentVariable("ANDROID_SDK_ROOT").orNull,
        providers.environmentVariable("ANDROID_HOME").orNull,
        sdkDirFromProps,
        "${providers.systemProperty("user.home").orNull.orEmpty()}/android-sdk"
    )
    for (root in roots) {
        val ndkRoot = File(root, "ndk")
        val candidates = ndkRoot.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }
        val latest = candidates?.lastOrNull()
        if (latest != null) return latest
    }
    return null
}

val cargoExecutable = findCargoExecutable()
val ndkDir = findNdkDir()
val hasCargo = cargoExecutable != null
val hasAndroidRustToolchain = hasCargo && ndkDir != null
val rustAndroidFlags = "-C link-arg=-Wl,-z,max-page-size=16384 -C link-arg=-Wl,--icf=safe"

val buildRustHostForTests = if (hasCargo) {
    tasks.register<Exec>("buildRustHostForTests") {
        group = "build"
        description = "Builds host libdextop_core.so for JVM unit tests"
        workingDir = rustCoreDir
        environment("CARGO_TARGET_DIR", rustHostTargetDir.absolutePath)
        commandLine(cargoExecutable!!.absolutePath, "build")
        inputs.dir(rustCoreDir.resolve("src"))
        inputs.file(rustCoreDir.resolve("Cargo.toml"))
        inputs.file(rustCoreDir.resolve("Cargo.lock"))
        outputs.file(rustHostTargetDir.resolve("debug/libdextop_core.so"))
    }
} else {
    tasks.register("buildRustHostForTests") {
        group = "build"
        description = "Stub: cargo not found, host Rust build skipped"
    }
}

val buildRustAndroid = if (hasAndroidRustToolchain) {
    tasks.register<Exec>("buildRustAndroid") {
        group = "build"
        description = "Builds aarch64-linux-android release libdextop_core.so"
        workingDir = rustCoreDir
        environment("CARGO_TARGET_DIR", rustAndroidTargetDir.absolutePath)
        environment(
            "CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER",
            rootProject.file("rust/android-clang.sh").absolutePath
        )
        environment("ANDROID_NDK_HOME", ndkDir!!.absolutePath)
        // ring (rustls provider) compiles C/asm: route cc/ar through the NDK wrappers.
        environment(
            "CC_aarch64_linux_android",
            rootProject.file("rust/android-clang.sh").absolutePath
        )
        environment(
            "AR_aarch64_linux_android",
            rootProject.file("rust/android-ar.sh").absolutePath
        )
        // 16KB ELF PT_LOAD alignment for Android 15/16 mmap + safe ICF.
        environment(
            "CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS",
            rustAndroidFlags
        )
        commandLine(
            cargoExecutable!!.absolutePath,
            "build",
            "--target",
            "aarch64-linux-android",
            "--release"
        )
        inputs.property("ndkHome", ndkDir.absolutePath)
        inputs.property("rustflags", rustAndroidFlags)
        inputs.dir(rustCoreDir.resolve("src"))
        inputs.file(rustCoreDir.resolve("Cargo.toml"))
        inputs.file(rustCoreDir.resolve("Cargo.lock"))
        inputs.file(rootProject.file("rust/android-clang.sh"))
        inputs.file(rootProject.file("rust/android-ar.sh"))
        outputs.file(rustAndroidTargetDir.resolve("aarch64-linux-android/release/libdextop_core.so"))
    }
} else {
    tasks.register("buildRustAndroid") {
        group = "build"
        description = "Stub: cargo or NDK not found, Android Rust build skipped"
    }
}

val copyRustCoreLib = if (hasAndroidRustToolchain) {
    tasks.register<Sync>("copyRustCoreLib") {
        group = "build"
        description = "Syncs libdextop_core.so into src/main/jniLibs/arm64-v8a"
        dependsOn(buildRustAndroid)
        from(rustAndroidTargetDir.resolve("aarch64-linux-android/release/libdextop_core.so"))
        into(layout.projectDirectory.dir("src/main/jniLibs/arm64-v8a"))
        outputs.file(
            layout.projectDirectory.file("src/main/jniLibs/arm64-v8a/libdextop_core.so")
        )
    }
} else {
    tasks.register("copyRustCoreLib") {
        group = "build"
        description = "Stub: Android Rust build skipped"
        dependsOn(buildRustAndroid)
    }
}

// mergeReleaseJniLibFolders (MergeSourceSetFolders) is the task that reads
// src/main/jniLibs; merge*NativeLibs consume its output. Depend from both.
tasks.matching { it.name.startsWith("merge") && it.name.contains("JniLib") }.configureEach {
    dependsOn(copyRustCoreLib)
}

tasks.withType<Test>().configureEach {
    dependsOn(buildRustHostForTests)
    systemProperty("java.library.path", rustHostTargetDir.resolve("debug").absolutePath)
}
