plugins {
    id("com.android.application")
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

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":m0c-core"))
}
