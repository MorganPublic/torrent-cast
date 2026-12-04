import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// The key that releases are signed with is not in this repository. A build that is told where one is, with
// -PtorrentCastSigning=<a properties file with storeFile, storePassword, keyAlias and keyPassword>, signs with
// it. Any other release build is signed with the debug key of the computer it is built on: good for trying it,
// but such a copy cannot be installed over one that was signed with another key.
val signing: Properties? = providers.gradleProperty("torrentCastSigning").orNull?.let { path ->
    Properties().apply { file(path).inputStream().use { load(it) } }
}

android {
    namespace = "app.torrentcast"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "app.torrentcast"
        // 28 (Android 9): what the torrent library needs.
        minSdk = 28
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"
    }

    signingConfigs {
        if (signing != null) {
            create("release") {
                storeFile = file(signing.getProperty("storeFile"))
                storePassword = signing.getProperty("storePassword")
                keyAlias = signing.getProperty("keyAlias")
                keyPassword = signing.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            optimization {
                enable = true
            }
            proguardFiles("proguard-rules.pro")
            // The processor types the build is for: ARM, 64-bit and 32-bit. Without this the VPN engine would
            // come along for Intel processors too, and the torrent engine does not. -PwithEmulator adds the
            // emulator's (x86-64) for both.
            ndk {
                abiFilters += listOf("arm64-v8a", "armeabi-v7a")
                if (providers.gradleProperty("withEmulator").isPresent) abiFilters += "x86_64"
            }
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    packaging {
        // The torrent engine's native part is 16 MB per processor type; packed, the download is a third of that.
        jniLibs.useLegacyPackaging = true
        // Two helpers of the VPN library for rooted devices, which this app does not use.
        jniLibs.excludes += listOf("**/libwg.so", "**/libwg-quick.so")
        // A file of kotlinx.coroutines for a debugger to attach with.
        resources.excludes += "DebugProbesKt.bin"
    }
    // The APK carries no list of its libraries in a form that only Google can read; README.md names them.
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

// The torrent engine's native part for the computer the tests run on (Windows), taken out of its jar: the
// engine's test runs against it, and is skipped where there is none.
val torrentNative = configurations.create("torrentNative")
val unpackTorrentNative = tasks.register<Copy>("unpackTorrentNative") {
    from({ torrentNative.map { zipTree(it) } }) { include("**/*.dll") }
    into(layout.buildDirectory.dir("torrent-native"))
    eachFile { path = name }
    includeEmptyDirs = false
}

tasks.withType<Test>().configureEach {
    dependsOn(unpackTorrentNative)
    systemProperty("libtorrent4j.jni.path", layout.buildDirectory.file("torrent-native/libtorrent4j.dll").get().asFile.absolutePath)
    // LocalSeeder does something only when tools/seed.ps1 runs it; said to Gradle, so that such a run is not
    // taken for a repeat of one without.
    val seed = providers.environmentVariable("TORRENT_CAST_SEED").orElse("")
    inputs.property("seed", seed)
    outputs.upToDateWhen { seed.get().isEmpty() }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.process)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.kotlinx.coroutines.android)
    debugImplementation(libs.androidx.compose.ui.tooling)

    // The torrent engine: libtorrent, through libtorrent4j. One native library per processor type;
    // x86-64 is only for the emulator, so only the debug build carries it.
    implementation(libs.libtorrent4j)
    implementation(libs.libtorrent4j.arm64)
    implementation(libs.libtorrent4j.arm)
    debugImplementation(libs.libtorrent4j.emulator)
    // -PwithEmulator: the optimised build with the emulator's native part too, to try that build in an emulator.
    if (providers.gradleProperty("withEmulator").isPresent) "releaseImplementation"(libs.libtorrent4j.emulator)

    // The built-in VPN: WireGuard's own library for Android apps (its userspace engine, about 1.4 MB packed
    // per processor type).
    implementation(libs.wireguard.tunnel)

    testImplementation(libs.junit)
    testImplementation(libs.json)
    "torrentNative"(libs.libtorrent4j.windows) { isTransitive = false }
}
