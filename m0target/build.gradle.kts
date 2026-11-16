plugins {
    id("com.android.application")
}

android {
    namespace = "dev.pocketagent.m0target"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.pocketagent.m0target"
        minSdk = 34
        targetSdk = 37
        versionCode = 1
        versionName = "0.0.1-m0c"
    }

    buildTypes {
        debug {
            isDebuggable = true
        }
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
