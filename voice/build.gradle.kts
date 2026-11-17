plugins {
    id("com.android.library")
}

android {
    namespace = "dev.pocketagent.voice"
    compileSdk = 37

    defaultConfig {
        minSdk = 34
        consumerProguardFiles("consumer-rules.pro")
        // sherpa-onnx ships four ABIs; the app is arm64 only (about 31 MB of native code).
        ndk {
            abiFilters += "arm64-v8a"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    // SecretStore (`asr`/`llm` keys) and the provider table for base-URL normalization.
    implementation(project(":agent"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("com.squareup.okhttp3:okhttp:4.12.1")
    // Offline engine: sherpa-onnx v2.0.1 AAR (Apache-2.0), downloaded from its GitHub release.
    implementation(files("libs/sherpa-onnx-2.0.1.aar"))
    // bzip2 + tar for the offline model archive (Android has no bzip2 API).
    implementation("org.apache.commons:commons-compress:1.27.1")
    compileOnly("org.json:json:20250517")
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.1")
    testImplementation("org.json:json:20250517")
}
