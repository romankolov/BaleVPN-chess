plugins {
    id("com.android.application")
    kotlin("android")
}

android {
    namespace = "ai.bale.chess.android"
    compileSdk = 34
    ndkVersion = "28.0.13004108"
    defaultConfig {
        applicationId = "ai.bale.chess"
        minSdk = 24
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
        isCoreLibraryDesugaringEnabled = true
    }
    kotlinOptions { jvmTarget = "11" }
    sourceSets["main"].java.srcDir(layout.buildDirectory.dir("generated/proxy-bridge"))
    sourceSets["main"].jniLibs.srcDir(file("../bale-vpn-android/rust/jniLibs"))
    packaging.resources.excludes += setOf("META-INF/INDEX.LIST", "META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*")
}

dependencies {
    implementation(project(":bale-chess"))
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.0.4")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
    androidTestImplementation("androidx.test:runner:1.5.2")
}

// Reuse unchanged Kotlin/JNI wrappers from the VPN app, while keeping all new
// application code in Java. Only the small facade set is included.
val syncProxyBridge by tasks.registering(Copy::class) {
    from("../bale-vpn-android/androidApp/src/main/kotlin")
    include("ai/bale/proxy/NativeContinuation.kt", "ai/bale/proxy/NativeJni.kt",
        "ai/bale/proxy/LkManagerNative.kt", "ai/bale/proxy/TunnelManagers.kt",
        "ai/bale/proxy/LkTunnel.kt", "ai/bale/proxy/tunnel/LiveKitStats.kt",
        "ai/bale/proxy/bale/*.kt")
    into(layout.buildDirectory.dir("generated/proxy-bridge"))
}
tasks.matching { it.name.startsWith("compile") && it.name.endsWith("Kotlin") }.configureEach { dependsOn(syncProxyBridge) }
// The JNI shim (`liblktunnel_jni.so`) is cross-compiled by the VPN app module's
// cargoBuild task; the chess app reuses those staged ABI folders unchanged.
// Host-only JVM unit tests don't need the .so, so they pass
// `-Pbale.chess.skipNative` to skip the NDK cross-compile.
val skipNative = (findProperty("bale.chess.skipNative") as String?)?.toBoolean() ?: false
tasks.named("preBuild").configure {
    dependsOn(syncProxyBridge)
    if (!skipNative) dependsOn(":androidApp:cargoBuild")
}
