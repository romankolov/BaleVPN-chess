plugins {
    `java-library`
}

group = "ai.bale"
version = "1.0.0"

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

repositories {
    mavenCentral()
    // chesslib is published by its author on JitPack. Pin the exact
    // version; do not use a changing/master snapshot in production.
    maven { url = uri("https://jitpack.io") }
}

dependencies {
    api("com.github.bhlangonijr:chesslib:1.3.7")
    implementation("com.google.code.gson:gson:2.11.0")
    testImplementation("junit:junit:4.13.2")
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.compilerArgs.add("-Xlint:all")
}

tasks.test {
    useJUnit()
    testLogging {
        events("passed", "failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

// Runs two bale-chess instances over the in-memory loopback harness.
// This is NOT a Bale connection: see docs/bale-chess-testing.md.
tasks.register<JavaExec>("loopbackDemo") {
    group = "verification"
    description = "Two-instance loopback game (in-memory channels, not a Bale call)"
    mainClass.set("ai.bale.chess.loopback.LoopbackDemo")
    classpath = sourceSets["main"].runtimeClasspath
}
