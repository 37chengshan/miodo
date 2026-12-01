// Standalone M0-D spike build: hand-written OkHttp ChatClient against the shared conformance oracle.
// Run from the repo root:  ./gradlew -p m0/llm/jvm/okhttp test
plugins {
    kotlin("jvm") version "2.4.21"
}

kotlin {
    jvmToolchain(17)
}

sourceSets {
    main {
        // The contract is included verbatim; this build never edits it.
        kotlin.srcDir("../contract/src")
    }
    test {
        // Shared, implementation-agnostic conformance runner (also used by the SDK build).
        kotlin.srcDir("../conformance/src")
    }
}

// Deliberately kept on 4.x: the OkHttp 5 compatibility MockWebServer fails the oracle's `tls-self-signed`
// case (the client resolves localhost to IPv6 and the server does not listen there). Revisit when that
// conformance case is ported to mockwebserver3.
val okhttpVersion = "4.12.1"
val jsonVersion = "20250517"
val junitVersion = "5.11.4"

dependencies {
    // Runtime footprint: okhttp only (org.json comes from the Android framework).
    implementation("com.squareup.okhttp3:okhttp:$okhttpVersion")
    compileOnly("org.json:json:$jsonVersion")

    testImplementation("org.json:json:$jsonVersion")
    testImplementation("com.squareup.okhttp3:mockwebserver:$okhttpVersion")
    testImplementation("org.junit.jupiter:junit-jupiter:$junitVersion")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.11.4")
}

tasks.test {
    useJUnitPlatform()
    // The conformance runner resolves cases.json + fixtures from this property.
    systemProperty("pocketagent.llm.root", file("../..").canonicalPath)
    // Oracle files live outside this build; make their changes rerun the tests.
    inputs.dir(file("../../fixtures"))
    inputs.file(file("../conformance/cases.json"))
    maxParallelForks = 1
    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
