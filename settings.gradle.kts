pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}
rootProject.name = "pocket-agent"
// M0 spike: minimal accessibility host used to measure device capabilities. Not the product app.
include(":m0host")

// M0-C: pure-JVM approval/stop/journal engine and its on-device test target app.
include(":m0c-core")
include(":m0target")
include(":m0c-lib")
include(":m0c")

// T10: main-app UI prototype (fake state, no engine wiring until M0-C passes).
include(":appui")

// M1: UI-facing agent session, fake, and real engine bridge.
include(":agent")

// VOICE: offline (sherpa-onnx) and cloud speech-to-text, recorder, model downloader.
include(":voice")
include(":agentdemo")

// MIKA-01: verbatim Mika agent-loop core (see mika-loop-core/UPSTREAM.md). Nothing in the app depends on it yet.
include(":mika-loop-core")
