plugins {
    id("com.android.application")
}

android {
    namespace = "dev.pocketagent.m0host"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.pocketagent.m0host"
        minSdk = 34
        targetSdk = 37
        versionCode = 1
        versionName = "0.0.1-m0"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
