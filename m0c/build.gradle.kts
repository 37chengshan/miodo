plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "dev.pocketagent.m0c"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.pocketagent.m0c"
        minSdk = 34
        targetSdk = 37
        versionCode = 1
        versionName = "0.0.1-m0c"
    }

    buildTypes {
        debug {
            // en-XA (longer text) and ar-XB (RTL) stress tests for every language we may ship.
            isPseudoLocalesEnabled = true
        }
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":m0c-core"))
    implementation(platform("androidx.compose:compose-bom:2026.08.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    debugImplementation("androidx.activity:activity-compose:1.13.0")
}
