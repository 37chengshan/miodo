import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// tt 11-21: a test build carries its model, so a fresh install (or a wiped emulator) runs a task without typing a key.
// Local test builds may load credentials from the ignored seed-model.properties file. Never share a seeded APK.
// Build a shareable test APK with -Pmiodo.unseeded; in that mode the credential file is never opened.
val seedModel = Properties().apply {
    if (!providers.gradleProperty("miodo.unseeded").isPresent) {
        file("seed-model.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
    }
}
fun seedField(name: String) = "\"" + (seedModel.getProperty(name) ?: "").replace("\\", "\\\\").replace("\"", "\\\"") + "\""

android {
    namespace = "dev.pocketagent.appui"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.pocketagent.appui.proto"
        minSdk = 34
        // 36, not 37: Android 17 puts NSD discovery behind a "connect to devices on your local network" picker for apps
        // targeting 37, and pairing finds the phone's own pairing port through NSD. On the vivo (11-21) every
        // "start pairing" raised that picker and the code field never appeared. Revisit when pairing stops using NSD.
        targetSdk = 36
        versionCode = 1
        versionName = "0.0.1-t10"
        // The offline speech engine (sherpa-onnx, :voice) ships arm64 only: its native libraries are
        // ~31 MB for that ABI alone, and four ABIs would add ~126 MB for no supported phone.
        ndk {
            abiFilters += "arm64-v8a"
        }
        buildConfigField("String", "SEED_BASE_URL", seedField("baseUrl"))
        buildConfigField("String", "SEED_MODEL", seedField("model"))
        buildConfigField("String", "SEED_KEY", seedField("key"))
        buildConfigField("String", "SEED_VISION_MODEL", seedField("visionModel"))
        // The DeepSeek key, for speech and (per tt 12-01) DeepSeek web search when searchKey is omitted.
        buildConfigField("String", "SEED_ASR_KEY", seedField("asrKey"))
        // Dedicated web search key (optional); takes precedence over SEED_ASR_KEY for DeepSeekSearch.
        buildConfigField("String", "SEED_SEARCH_KEY", seedField("searchKey"))
    }

    buildTypes {
        debug {
            isPseudoLocalesEnabled = true
        }
        // For trying on a phone: not debuggable, so Compose runs at full speed; signed with the debug key.
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    buildFeatures { compose = true; buildConfig = true }

    // Packed mascot clips are opened with openFd, which needs them stored, not deflated.
    androidResources { noCompress += listOf("webp", "mp4") }

    testOptions { unitTests { isIncludeAndroidResources = true } }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":agent"))
    // VOICE: recorder, cloud/offline speech engines, model downloader.
    implementation(project(":voice"))
    implementation(project(":m0c-lib"))
    testImplementation("junit:junit:4.13.2")
    implementation(platform("androidx.compose:compose-bom:2026.08.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.animation:animation")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.0")
    // Installs the Compose libraries' baseline profiles on sideloaded release builds (faster first frames, less jank).
    implementation("androidx.profileinstaller:profileinstaller:1.4.0")
    // Liquid glass (ui-37-design template): Kyant0/AndroidLiquidGlass, Apache-2.0.
    implementation("io.github.kyant0:backdrop:2.0.0")
    // In-app camera, same version as xiaopiao's InAppCamera.
    implementation("androidx.camera:camera-camera2:1.4.1")
    implementation("androidx.camera:camera-lifecycle:1.4.1")
    implementation("androidx.camera:camera-view:1.4.1")

    // C2: reply Markdown parsing (BSD-2-Clause). Three artifacts, one version: the parser, GFM tables (the chat
    // renders them as a scrollable table) and GFM strikethrough. See NOTICE and loop/evidence/SMC-C/README.md.
    implementation("org.commonmark:commonmark:0.30.1")
    implementation("org.commonmark:commonmark-ext-gfm-tables:0.30.1")
    implementation("org.commonmark:commonmark-ext-gfm-strikethrough:0.30.1")

    // L1 UI gate (LOOP v2): Compose semantics checks on the JVM, no emulator.
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.18")
    // The model settings gate answers the probe's HTTP in-process (an interceptor), so it needs the client type.
    testImplementation("com.squareup.okhttp3:okhttp:4.12.1")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("androidx.test:core-ktx:1.7.0")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
