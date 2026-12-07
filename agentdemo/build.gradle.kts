plugins {
    id("com.android.application")
}

android {
    namespace = "dev.pocketagent.agentdemo"
    compileSdk = 37
    defaultConfig {
        applicationId = "dev.pocketagent.agentdemo"
        minSdk = 33
        targetSdk = 37
        versionCode = 1
        versionName = "0.0.1"
    }
    buildFeatures { buildConfig = true }
}

dependencies {
    implementation(project(":agent"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
}
