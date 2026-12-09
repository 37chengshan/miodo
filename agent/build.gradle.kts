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
    // F3: the Mika loop's model/record/observation types the adapter bridges to (see agent/.../mika/).
    // `api`: the adapter's public surface names Mika's Message/Part/ModelReply, so a host building a fake
    // model for a replay test needs those types too, exactly as it needs the scheduling contract above.
    api(project(":mika-loop-core"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    compileOnly("org.json:json:20260814")
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:5.5.1")
    testImplementation("org.json:json:20260814")
    // LANE OBS tests read Mika's tool results as kotlinx JSON (mika-loop-core keeps the library implementation-only).
    testImplementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    // R4 host test: a real EngineSession/startEngine under a Robolectric Android runtime, with a real M0cService
    // instance and fake origins. Same versions the appui gate tests already resolve.
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("androidx.test:core-ktx:1.7.0")
}

/**
 * The device-backed tests opt in through `-Dpa.real.adb=<serial>`; a Gradle test JVM does not inherit `-D` by itself.
 *
 * Without the property the test's `assumeTrue` skips it, so the normal suite stays hermetic. With it, a test that
 * says so talks to the serial named and is skipped on every other machine.
 */
tasks.withType<Test>().configureEach {
    listOf("pa.real.adb", "pa.real.display").forEach { name ->
        System.getProperty(name)?.let { systemProperty(name, it) }
    }
}

/**
 * M10a: the online planner evaluation, run by whoever owns the provider quota.
 *
 * Deliberately not part of `check` or `test`: it calls a real endpoint and spends tokens. Endpoint, model and key
 * come only from the environment (`PLANNER_EVAL_BASE` / `PLANNER_EVAL_MODEL` / `PLANNER_EVAL_KEY`); nothing is
 * read from a properties file, and the key is never printed or written into the report.
 */
tasks.register<JavaExec>("plannerEval") {
    group = "verification"
    description = "Run the M10a case file against a real OpenAI-compatible endpoint (env: PLANNER_EVAL_BASE, PLANNER_EVAL_MODEL, PLANNER_EVAL_KEY)"
    dependsOn("compileDebugUnitTestSources")
    classpath = tasks.named<org.gradle.api.tasks.testing.Test>("testDebugUnitTest").get().classpath
    mainClass.set("dev.pocketagent.agent.eval.PlannerEval")
    listOf(
        "PLANNER_EVAL_BASE", "PLANNER_EVAL_MODEL", "PLANNER_EVAL_KEY",
        "PLANNER_EVAL_DATE", "PLANNER_EVAL_OUT",
    ).forEach { name -> System.getenv(name)?.let { environment(name, it) } }
}
