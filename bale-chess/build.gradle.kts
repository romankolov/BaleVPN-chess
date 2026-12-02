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
