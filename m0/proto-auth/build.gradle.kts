// M0-C approval round-trip prototype. Standalone build (own settings.gradle.kts).
// Versions mirror the root build: AGP 9.2.1 (built-in Kotlin), compileSdk 37, minSdk 34.
plugins {
    id("com.android.application") version "9.2.1"
}

android {
    namespace = "dev.pocketagent.protoauth"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.pocketagent.protoauth"
        minSdk = 34
        targetSdk = 37
        versionCode = 1
        versionName = "0.0.1"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
}
