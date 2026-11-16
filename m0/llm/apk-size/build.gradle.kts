// M0-D W3 spike: what does each ChatClient cost in a real R8-minified release APK?
// Standalone build (own settings.gradle.kts). Versions mirror the root build:
// AGP 9.2.1, Kotlin 2.3.0 (pinned through the compose plugin, like the root build does),
// compileSdk 37, minSdk 34, targetSdk 37.
//
//   ./gradlew -p m0/llm/apk-size assembleBaselineRelease assembleOkhttpRelease assembleSdkRelease
plugins {
    id("com.android.application") version "9.2.1"
    // Not applied: this only pins the Kotlin Gradle plugin used by AGP's built-in Kotlin to 2.3.0.
    id("org.jetbrains.kotlin.plugin.compose") version "2.3.0" apply false
}

android {
    namespace = "dev.pocketagent.apksize"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.pocketagent.apksize"
        minSdk = 34
        targetSdk = 37
        versionCode = 1
        versionName = "0.0.1"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    signingConfigs {
        create("debugKey") {
            storeFile = File(System.getProperty("user.home"), ".android/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    flavorDimensions += "llm"

    productFlavors {
        // No LLM client at all: the size floor (app + Kotlin stdlib only).
        create("baseline") {
            dimension = "llm"
        }
        // Hand-written OkHttp ChatClient + contract.
        create("okhttp") {
            dimension = "llm"
        }
        // Official openai-java SDK ChatClient + contract.
        create("sdk") {
            dimension = "llm"
        }
        // Not measured: release build that replays the JSON/tool-call oracle cases in-process
        // against the R8-minified OkHttpChatClient, with MockWebServer served from app assets.
        create("verify") {
            dimension = "llm"
        }
    }

    sourceSets {
        // Sources are included in place; nothing is copied or edited.
        getByName("okhttp") {
            kotlin.srcDirs(
                "../jvm/okhttp/src/main/kotlin",
                "../jvm/contract/src",
                "src/harness/kotlin",
            )
        }
        getByName("sdk") {
            kotlin.srcDirs(
                "../jvm/sdk/src/main/kotlin",
                "../jvm/contract/src",
                "src/harness/kotlin",
            )
        }
        getByName("verify") {
            kotlin.srcDirs(
                "../jvm/okhttp/src/main/kotlin",
                "../jvm/contract/src",
            )
            // Oracle + fixtures are packaged read-only; they are not copied or edited.
            assets.srcDirs("../fixtures", "../jvm/conformance")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.getByName("debugKey")
        }
    }
}

dependencies {
    // org.json comes from the Android framework (android.jar), so the OkHttp client needs no JSON dep.
    "okhttpImplementation"("com.squareup.okhttp3:okhttp:4.12.1")
    "sdkImplementation"("com.openai:openai-java:4.105.0")
    "verifyImplementation"("com.squareup.okhttp3:okhttp:4.12.1")
    "verifyImplementation"("com.squareup.okhttp3:mockwebserver:4.12.1")
}
