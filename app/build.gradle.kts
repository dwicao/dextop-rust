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
        versionCode = 1
        versionName = "1.0.0"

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
            useLegacyPackaging = true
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
// Both tasks are skipped (onlyIf) when cargo is not installed; the APK then
// builds without the Rust core and RustCore.available stays false at
// runtime (CI installs a Rust toolchain — see .github/workflows/build.yml).
// ---------------------------------------------------------------------------

val rustCoreDir = rootProject.file("rust/dextop-core")
val rustHostTargetDir = rootProject.file("build/rust-host")
val rustAndroidTargetDir = rootProject.file("build/rust-android")

fun findCargoExecutable(): File? {
    val cargoHome = System.getenv("CARGO_HOME")?.takeIf { it.isNotBlank() }
        ?: "${System.getProperty("user.home")}/.cargo"
    val direct = File(cargoHome, "bin/cargo")
    if (direct.exists()) return direct
    val pathEnv = System.getenv("PATH").orEmpty()
    for (dir in pathEnv.split(File.pathSeparator)) {
        val candidate = File(dir, "cargo")
        if (candidate.exists()) return candidate
    }
    return null
}

fun findNdkDir(): File? {
    System.getenv("ANDROID_NDK_HOME")?.takeIf { it.isNotBlank() }?.let { return File(it) }
    val roots = listOfNotNull(
        System.getenv("ANDROID_SDK_ROOT"),
        System.getenv("ANDROID_HOME"),
        rootProject.file("local.properties").takeIf { it.exists() }?.let { props ->
            props.readLines().firstOrNull { it.startsWith("sdk.dir=") }
                ?.removePrefix("sdk.dir=")?.trim()
        },
        "${System.getProperty("user.home")}/android-sdk"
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

val buildRustHostForTests = tasks.register<Exec>("buildRustHostForTests") {
    group = "build"
    description = "Builds host libdextop_core.so for JVM unit tests"
    workingDir = rustCoreDir
    environment("CARGO_TARGET_DIR", rustHostTargetDir.absolutePath)
    commandLine("cargo", "build")
    onlyIf("cargo not found; skipping host Rust build") { cargoExecutable != null }
    inputs.dir(rustCoreDir.resolve("src"))
    inputs.file(rustCoreDir.resolve("Cargo.toml"))
    outputs.file(rustHostTargetDir.resolve("debug/libdextop_core.so"))
}

val buildRustAndroid = tasks.register<Exec>("buildRustAndroid") {
    group = "build"
    description = "Builds aarch64-linux-android release libdextop_core.so"
    workingDir = rustCoreDir
    environment("CARGO_TARGET_DIR", rustAndroidTargetDir.absolutePath)
    environment(
        "CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER",
        rootProject.file("rust/android-clang.sh").absolutePath
    )
    if (ndkDir != null) {
        environment("ANDROID_NDK_HOME", ndkDir.absolutePath)
    }
    commandLine("cargo", "build", "--target", "aarch64-linux-android", "--release")
    onlyIf("cargo or NDK not found; skipping Android Rust build") {
        cargoExecutable != null && ndkDir != null
    }
    inputs.dir(rustCoreDir.resolve("src"))
    inputs.file(rustCoreDir.resolve("Cargo.toml"))
    inputs.file(rootProject.file("rust/android-clang.sh"))
    outputs.file(rustAndroidTargetDir.resolve("aarch64-linux-android/release/libdextop_core.so"))
}

val copyRustCoreLib = tasks.register<Copy>("copyRustCoreLib") {
    group = "build"
    description = "Copies libdextop_core.so into src/main/jniLibs/arm64-v8a"
    dependsOn(buildRustAndroid)
    from(rustAndroidTargetDir.resolve("aarch64-linux-android/release/libdextop_core.so"))
    into(layout.projectDirectory.dir("src/main/jniLibs/arm64-v8a"))
    onlyIf("Rust Android build was skipped") { cargoExecutable != null && ndkDir != null }
}

tasks.withType<Task>().configureEach {
    if (name == "mergeReleaseNativeLibs" || name == "mergeDebugNativeLibs") {
        dependsOn(copyRustCoreLib)
    }
}

tasks.withType<Test>().configureEach {
    dependsOn(buildRustHostForTests)
    systemProperty("java.library.path", rustHostTargetDir.resolve("debug").absolutePath)
}
