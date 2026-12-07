plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "dev.pocketagent.m0c.shell"
    compileSdk = 37
    defaultConfig {
        applicationId = "dev.pocketagent.m0c"
        minSdk = 33
        targetSdk = 37
        versionCode = 1
        versionName = "0.0.1-m0c"
    }
    buildTypes { debug { isPseudoLocalesEnabled = true } }
    buildFeatures { buildConfig = true; compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":m0c-lib"))
    implementation(platform("androidx.compose:compose-bom:2026.08.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    debugImplementation("androidx.activity:activity-compose:1.13.0")
}
