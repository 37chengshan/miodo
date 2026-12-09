plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.plugin.compose")
}

import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
android {
    namespace = "dev.pocketagent.m0c"
    compileSdk = 37
    defaultConfig { minSdk = 34 }
    buildFeatures { buildConfig = true; compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":m0c-core"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    // Text in a screen the accessibility tree cannot describe (Android 14's accessibilityDataSensitive page is
    // the case that forced this). Bundled models, so no GMS dependency at runtime — Mika made the same choice
    // for phones sold where Google Play services are not available.
    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.activity:activity-compose:1.13.0")
    testImplementation("junit:junit:4.13.2")
}

// ---------------------------------------------------------------- virtual-display helper
// The shell-side helper is Java source (m0c-lib/src/main/helper). It must be compiled to dex and
// shipped as an asset: only a `shell` process may create a hostable virtual display, and only a
// dex on app_process's CLASSPATH can be run that way. The dex is built here, never committed.

val helperSourceDir = layout.projectDirectory.dir("src/main/helper")
// The helper's pure-Java parts (the frame row-stride copy, the display-flag policy) live in the library's own
// sources so the JVM tests can compile them, and are handed to the helper's javac as well. No AOSP APIs in them, so
// both compilers accept them.
val helperSharedDir = layout.projectDirectory.dir("src/main/java/com/pocketagent/helper")
val helperOutDir = layout.buildDirectory.dir("generated/helperAssets")

val buildHelperDex by tasks.registering {
    description = "Compiles the virtual-display helper and packages it as assets/pa-helper.jar"
    group = "build"
    // Re-run whenever the helper source changes.
    inputs.dir(helperSourceDir)
    inputs.dir(helperSharedDir)
    outputs.dir(helperOutDir)

    doLast {
        val sdk = System.getenv("ANDROID_HOME")?.let { File(it) }
            ?: File("${System.getProperty("user.home")}/Library/Android/sdk")
        require(sdk.isDirectory) { "ANDROID_HOME not found: $sdk" }
        val buildTools = sdk.resolve("build-tools").listFiles()
            ?.filter { it.isDirectory }?.maxByOrNull { it.name }
            ?: error("no build-tools under $sdk")
        val platform = sdk.resolve("platforms").listFiles()
            ?.filter { it.isDirectory }?.maxByOrNull { it.name }
            ?: error("no platform under $sdk")
        val androidJar = platform.resolve("android.jar")
        require(androidJar.isFile) { "missing $androidJar" }
        // build-tools and the JDK name their launchers differently on Windows (d8.bat/javac.exe); the helper
        // build has to work from a Mac, a Linux CI runner and the Windows build node alike.
        val d8 = listOf("d8", "d8.bat").map { buildTools.resolve(it) }.firstOrNull { it.isFile }
            ?: error("missing d8 or d8.bat in $buildTools")

        val work = layout.buildDirectory.dir("helperWork").get().asFile
        work.deleteRecursively()
        val classes = File(work, "classes").apply { mkdirs() }
        val dexDir = File(work, "dex").apply { mkdirs() }

        val javaFiles = (helperSourceDir.asFile.walkTopDown() + helperSharedDir.asFile.walkTopDown())
            .filter { it.extension == "java" }.toList()
        check(javaFiles.isNotEmpty()) { "no helper sources under $helperSourceDir" }
        val javac = listOf("javac", "javac.exe")
            .map { File(System.getProperty("java.home"), "bin/$it") }
            .firstOrNull { it.isFile }
            ?: error("javac not found in ${System.getProperty("java.home")}")
        providers.exec {
            commandLine(
                // UTF-8 explicitly: the helper comments are UTF-8, but a Windows javac defaults to the system
                // charset (GBK here) and then refuses the source as unmappable.
                javac.absolutePath, "--release", "8", "-encoding", "UTF-8", "-nowarn",
                "-classpath", androidJar.absolutePath,
                "-d", classes.absolutePath,
            )
            args(javaFiles.map { it.absolutePath })
        }.result.get().assertNormalExitValue()

        val classFiles = classes.walkTopDown().filter { it.name.endsWith(".class") }.map { it.absolutePath }.toList()
        providers.exec {
            commandLine(d8.absolutePath, "--lib", androidJar.absolutePath, "--min-api", "29", "--output", dexDir.absolutePath)
            args(classFiles)
        }.result.get().assertNormalExitValue()

        val assets = helperOutDir.get().asFile.apply { mkdirs() }
        val helperJar = File(assets, "pa-helper.jar")
        JarOutputStream(helperJar.outputStream()).use { jar ->
            val dex = File(dexDir, "classes.dex")
            check(dex.isFile) { "d8 produced no classes.dex" }
            jar.putNextEntry(JarEntry("classes.dex"))
            dex.inputStream().use { it.copyTo(jar) }
            jar.closeEntry()
        }
        logger.lifecycle("helper dex: ${helperJar.length()} bytes")
    }
}

// The helper dex is a build output, not a checked-in file. The variant API is used (the plain
// source-set list knocks over the library plugin in this AGP version), and the merge tasks that can
// be affected are wired to it explicitly.
// The task's declared output, in the shape the variant assets API wants.
val helperAssetsDir: DirectoryProperty = objects.directoryProperty().also { it.set(helperOutDir) }

androidComponents {
    onVariants { variant ->
        if (variant.buildType == "debug" || variant.buildType == "release") {
            variant.sources.assets?.addGeneratedSourceDirectory(buildHelperDex) { helperAssetsDir }
        }
    }
}

tasks.matching { it.name.startsWith("merge") && it.name.endsWith("Assets") }.configureEach {
    dependsOn(buildHelperDex)
}
tasks.matching { it.name.startsWith("package") }.configureEach {
    dependsOn(buildHelperDex)
}
