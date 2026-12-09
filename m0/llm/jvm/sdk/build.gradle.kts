plugins {
    kotlin("jvm") version "2.4.21"
}

group = "dev.pocketagent"
version = "0.0.1"

kotlin {
    jvmToolchain(17)
}

sourceSets {
    main {
        // M0-D contract, owned by the coordinator; included read-only.
        kotlin.srcDir("../contract/src")
    }
    test {
        // Shared conformance runner (worker W1). May be absent early on;
        // an empty/absent srcDir is a no-op for Gradle.
        kotlin.srcDir("../conformance/src")
    }
}

dependencies {
    // Deliberately kept on the versions the M0-D oracle certified: the sdk conformance suite asserts
    // this adapter's error mapping, and openai-java 4.115 no longer matches it (20/61 red).
    implementation("com.openai:openai-java:4.105.0")

    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.json:json:20240303")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
    // The shared conformance runner locates cases.json and fixtures under m0/llm.
    systemProperty("pocketagent.llm.root", file("../..").absoluteFile.normalize().path)
    testLogging {
        events("passed", "failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStandardStreams = true
    }
}
