plugins {
    id("com.android.library")
}

android {
    namespace = "dev.pocketagent.agent"
    compileSdk = 37

    buildFeatures { buildConfig = true }

    defaultConfig {
        minSdk = 34
        consumerProguardFiles("consumer-rules.pro")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":m0c-lib"))
    // App-blocklist lives in the engine core, and the session refuses a blocked plan before dispatch. `api`: the
    // scheduling contract the app's plans page implements names core types (TriggerDefinition, TriggerSnapshot),
    // so a host must see them to implement or read it.
    api(project(":m0c-core"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("com.squareup.okhttp3:okhttp:4.12.1")
    compileOnly("org.json:json:20250517")
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.1")
    testImplementation("org.json:json:20250517")
}
