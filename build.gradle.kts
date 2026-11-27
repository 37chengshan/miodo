plugins {
    id("com.android.application") version "9.2.1" apply false
    id("com.android.library") version "9.2.1" apply false
    // Pins the Kotlin Gradle plugin used by AGP's built-in Kotlin to 2.3.0.
    id("org.jetbrains.kotlin.plugin.compose") version "2.3.0" apply false
    id("org.jetbrains.kotlin.jvm") version "2.3.0" apply false
    // MIKA-01: the ported Mika loop keeps its @Serializable model and record types.
    id("org.jetbrains.kotlin.plugin.serialization") version "2.3.0" apply false
}
