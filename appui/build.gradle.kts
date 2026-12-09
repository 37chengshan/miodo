import java.util.Properties
import java.util.zip.ZipFile

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// tt 11-21: a test build carries its model, so a fresh install (or a wiped emulator) runs a task without typing a key.
// Local test builds may load credentials from the ignored seed-model.properties file. Never share a seeded APK.
// Build a shareable test APK with -Pmiodo.unseeded; in that mode the credential file is never opened.
// 12-01: debug/test builds carry the local seed by default. A release APK ships without a credential unless tt
// explicitly asks for his personal package with -Pmiodo.seed=true (then seed-model.properties also applies to
// release). verifyReleaseHasNoSeedKey fails a default release build if a credential ever reaches the APK and
// steps aside only for that explicit personal package.
val releaseSeedEnabled = providers.gradleProperty("miodo.seed").orNull == "true" &&
    !providers.gradleProperty("miodo.unseeded").isPresent
val seedModel = Properties().apply {
    if (!providers.gradleProperty("miodo.unseeded").isPresent) {
        file("seed-model.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
    }
}
fun seedField(name: String) = "\"${(seedModel.getProperty(name) ?: "").replace("\\", "\\\\").replace("\"", "\\\"")}\""

/** Plain byte search for [verifyReleaseHasNoSeedKey]: APK entries are compressed, so the file cannot be grepped. */
fun ByteArray.indexOfBytes(needle: ByteArray): Int {
    if (needle.isEmpty()) return -1
    var i = 0
    while (i <= size - needle.size) {
        if (this[i] == needle[0]) {
            var j = 1
            while (j < needle.size && this[i + j] == needle[j]) j++
            if (j == needle.size) return i
        }
        i++
    }
    return -1
}

/** [ByteArray.indexOfBytes] for an entry too large to hold in memory; keeps the needle-sized overlap between chunks. */
fun java.io.InputStream.containsBytes(needle: ByteArray): Boolean {
    val buffer = ByteArray(64 * 1024)
    var tail = ByteArray(0)
    while (true) {
        val read = read(buffer)
        if (read < 0) return false
        val chunk = if (tail.isEmpty()) buffer.copyOf(read) else tail + buffer.copyOf(read)
        if (chunk.indexOfBytes(needle) >= 0) return true
        val keep = minOf(needle.size - 1, chunk.size)
        tail = chunk.copyOfRange(chunk.size - keep, chunk.size)
    }
}

/**
 * Release packaging guard (12-01): a release APK must never contain a model credential from the local, git-ignored
 * seed-model.properties. Release builds compile without the seed, so this should always pass; it exists to fail
 * loudly if a future change wires the seed back into release. Only the credential names are reported, never values.
 */
val verifyReleaseHasNoSeedKey by tasks.registering {
    group = "verification"
    description = "Fails when a release APK contains a key from the local seed-model.properties."
    val apkDir = layout.buildDirectory.dir("outputs/apk/release")
    val seedFile = layout.projectDirectory.file("seed-model.properties").asFile
    inputs.dir(apkDir).optional()
    // A missing seed file is the normal CI case. A file input would fail task validation before the task could
    // log that it has nothing to check, so track presence and fingerprint as plain properties instead.
    inputs.property("seedFile", seedFile.isFile)
    inputs.property("seedFingerprint", if (seedFile.isFile) "${seedFile.length()}:${seedFile.lastModified()}" else "absent")
    // The guard's behaviour changes with the personal-package switch, so it must not be considered up-to-date
    // when the switch flips between two runs over the same APK directory.
    inputs.property("releaseSeedEnabled", releaseSeedEnabled)
    doLast {
        if (releaseSeedEnabled) {
            logger.lifecycle("verifyReleaseHasNoSeedKey: -Pmiodo.seed=true, personal package may carry the seed")
            return@doLast
        }
        if (!seedFile.isFile) {
            logger.lifecycle("verifyReleaseHasNoSeedKey: no seed-model.properties, nothing to check")
            return@doLast
        }
        val seed = Properties().apply { seedFile.inputStream().use { load(it) } }
        val secrets = listOf("key", "asrKey", "searchKey").map { it to seed.getProperty(it) }
            .mapNotNull { (name, value) ->
                value?.trim()?.takeIf { it.isNotEmpty() }?.let { name to it.toByteArray(Charsets.UTF_8) }
            }
        if (secrets.isEmpty()) {
            logger.lifecycle("verifyReleaseHasNoSeedKey: the seed file has no key/asrKey/searchKey, nothing to check")
            return@doLast
        }
        val apks = apkDir.get().asFile.listFiles { entry -> entry.isFile && entry.extension == "apk" }.orEmpty()
        if (apks.isEmpty()) {
            throw GradleException("verifyReleaseHasNoSeedKey: no release APK under ${apkDir.get().asFile}")
        }
        for (apk in apks) {
            ZipFile(apk).use { zip ->
                for (entry in zip.entries()) {
                    // Native libraries cannot be reached by a BuildConfig constant and are the only multi-MB entries.
                    if (entry.isDirectory || entry.name.startsWith("lib/")) continue
                    val inMemory = entry.size in 0..(32L * 1024 * 1024)
                    val hit = secrets.firstOrNull { (_, needle) ->
                        zip.getInputStream(entry).use { stream ->
                            if (inMemory) stream.readBytes().indexOfBytes(needle) >= 0 else stream.containsBytes(needle)
                        }
                    }?.first
                    if (hit != null) {
                        throw GradleException(
                            "release APK ${apk.name} contains the '$hit' credential from appui/seed-model.properties; " +
                                "release builds must ship without a model key (the owner enters it in the app).",
                        )
                    }
                }
            }
        }
        logger.lifecycle("verifyReleaseHasNoSeedKey: ${apks.size} release APK(s) carry no seed credential")
    }
}

/**
 * Release reflection contract (12-01): the 11-30 vivo crash was R8 renaming a field that production code reached
 * by name (NoSuchFieldException "No field files in class os1"), and the same failure would recur for any name-based
 * lookup whose keep rule is dropped. This reads R8's mapping output and fails when a name the release build depends
 * on was renamed or removed. It runs after assembleRelease, so a release build cannot pass CI with a broken contract.
 */
val verifyReleaseReflectionNames by tasks.registering {
    group = "verification"
    description = "Fails when R8 renames a reflective name the release build depends on."
    val mapping = layout.buildDirectory.file("outputs/mapping/release/mapping.txt")
    inputs.file(mapping).optional()
    doLast {
        val file = mapping.get().asFile
        if (!file.isFile) {
            throw GradleException("verifyReleaseReflectionNames: ${file.path} is missing; run :appui:assembleRelease")
        }
        val lines = file.readLines()
        val failures = ArrayList<String>()

        fun requireKeptClass(name: String) {
            if (lines.none { it == "$name -> $name:" }) failures += "class $name was renamed or removed"
        }

        fun requireKeptField(owner: String, field: String) {
            val start = lines.indexOfFirst { it.startsWith("$owner -> ") || it == "$owner -> $owner:" }
            if (start < 0) {
                failures += "class $owner was renamed or removed"
                return
            }
            // R8 writes `# {"id":...}` metadata comments between the class header and its members; they are
            // part of the block. The next class header is a non-indented, non-comment line.
            val end = (start + 1 until lines.size).firstOrNull { idx ->
                val line = lines[idx]
                line.isNotBlank() && !line.startsWith("    ") && !line.startsWith("#")
            } ?: lines.size
            val kept = lines.subList(start + 1, end).any { line ->
                val parts = line.trim().split(" -> ")
                parts.size == 2 && parts[0].substringAfterLast(' ') == field && parts[1] == field
            }
            if (!kept) failures += "field $owner.$field was renamed or removed"
        }

        // The accessibility entry point and every manifest component are instantiated by class name.
        listOf(
            "dev.pocketagent.m0c.M0cService",
            "dev.pocketagent.appui.MiodoApplication",
            "dev.pocketagent.appui.MainActivity",
            "dev.pocketagent.appui.CapsuleTileService",
        ).forEach { requireKeptClass(it) }
        // The 11-30 crash field, and the serialization surfaces R8 must not fold into the model class: the
        // generated serializer (looked up through the companion) and the companion field itself.
        requireKeptField("dev.pocketagent.agent.files.FolderSandboxHost", "files")
        requireKeptClass("com.wangzan101.mika.core.record.RunEvent\$TaskStarted\$\$serializer")
        requireKeptField("com.wangzan101.mika.core.model.Message", "Companion")

        if (failures.isNotEmpty()) {
            throw GradleException("release reflection contract broken by R8:\n" + failures.joinToString("\n"))
        }
        logger.lifecycle("verifyReleaseReflectionNames: release mapping keeps the reflective names")
    }
}

tasks.matching { it.name == "assembleRelease" }.configureEach {
    finalizedBy(verifyReleaseHasNoSeedKey, verifyReleaseReflectionNames)
}

android {
    namespace = "dev.pocketagent.appui"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.pocketagent.appui.proto"
        minSdk = 34
        // 36, not 37: Android 17 puts NSD discovery behind a "connect to devices on your local network" picker for apps
        // targeting 37, and pairing finds the phone's own pairing port through NSD. On the vivo (11-21) every
        // "start pairing" raised that picker and the code field never appeared. Revisit when pairing stops using NSD.
        targetSdk = 36
        versionCode = 1
        versionName = "0.0.1-t10"
        // The offline speech engine (sherpa-onnx, :voice) ships arm64 only: its native libraries are
        // ~31 MB for that ABI alone, and four ABIs would add ~126 MB for no supported phone.
        ndk {
            abiFilters += "arm64-v8a"
        }

    }

    buildTypes {
        debug {
            isPseudoLocalesEnabled = true
            // Only the debug/test build carries the local seed; release must not (see verifyReleaseHasNoSeedKey).
            buildConfigField("String", "SEED_BASE_URL", seedField("baseUrl"))
            buildConfigField("String", "SEED_MODEL", seedField("model"))
            buildConfigField("String", "SEED_KEY", seedField("key"))
            // The vision role may name a seeing model; empty means "same as main".
            buildConfigField("String", "SEED_VISION_MODEL", seedField("visionModel"))
            // The DeepSeek key, for speech only (tt 11-20): it lands in the ASR slot, never the planner's.
            buildConfigField("String", "SEED_ASR_KEY", seedField("asrKey"))
            // Optional dedicated web-search key; DeepSeekSearch falls back to SEED_ASR_KEY (tt 12-01).
            buildConfigField("String", "SEED_SEARCH_KEY", seedField("searchKey"))
        }
        // For trying on a phone: not debuggable, so Compose runs at full speed; signed with the debug key.
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("debug")
            // By default a release APK carries no credential (the owner enters the key in the app); MainActivity
            // checks SEED_KEY before seeding anything, so empty values are inert. `-Pmiodo.seed=true` builds tt's
            // personal package with the local seed so a fresh install runs without typing the key.
            buildConfigField("String", "SEED_BASE_URL", if (releaseSeedEnabled) seedField("baseUrl") else "\"\"")
            buildConfigField("String", "SEED_MODEL", if (releaseSeedEnabled) seedField("model") else "\"\"")
            buildConfigField("String", "SEED_KEY", if (releaseSeedEnabled) seedField("key") else "\"\"")
            buildConfigField("String", "SEED_VISION_MODEL", if (releaseSeedEnabled) seedField("visionModel") else "\"\"")
            buildConfigField("String", "SEED_ASR_KEY", if (releaseSeedEnabled) seedField("asrKey") else "\"\"")
            buildConfigField("String", "SEED_SEARCH_KEY", if (releaseSeedEnabled) seedField("searchKey") else "\"\"")
        }
    }

    buildFeatures { compose = true; buildConfig = true }

    // Packed mascot clips are opened with openFd, which needs them stored, not deflated.
    androidResources { noCompress += listOf("webp", "mp4") }

    testOptions { unitTests { isIncludeAndroidResources = true } }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":agent"))
    // VOICE: recorder, cloud/offline speech engines, model downloader.
    implementation(project(":voice"))
    implementation(project(":m0c-lib"))
    testImplementation("junit:junit:4.13.2")
    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.animation:animation")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.1")
    // Installs the Compose libraries' baseline profiles on sideloaded release builds (faster first frames, less jank).
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
    // Liquid glass (ui-37-design template): Kyant0/AndroidLiquidGlass, Apache-2.0.
    implementation("io.github.kyant0:backdrop:2.0.1")
    // In-app camera, same version as xiaopiao's InAppCamera.
    implementation("androidx.camera:camera-camera2:1.7.0")
    implementation("androidx.camera:camera-lifecycle:1.7.0")
    implementation("androidx.camera:camera-view:1.7.0")

    // C2: reply Markdown parsing (BSD-2-Clause). Three artifacts, one version: the parser, GFM tables (the chat
    // renders them as a scrollable table) and GFM strikethrough. See NOTICE and loop/evidence/SMC-C/README.md.
    implementation("org.commonmark:commonmark:0.30.1")
    implementation("org.commonmark:commonmark-ext-gfm-tables:0.30.1")
    implementation("org.commonmark:commonmark-ext-gfm-strikethrough:0.30.1")

    // L1 UI gate (LOOP v2): Compose semantics checks on the JVM, no emulator.
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.18.1")
    // The model settings gate answers the probe's HTTP in-process (an interceptor), so it needs the client type.
    testImplementation("com.squareup.okhttp3:okhttp:5.5.1")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("androidx.test:core-ktx:1.7.0")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
