pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven { url = uri("https://jitpack.io") }
    }
}

rootProject.name = "BaleProxy"
include(":androidApp")

// Chess is a separate application; the existing VPN module is unchanged.
include(":bale-chess", ":bale-chess-app")
project(":bale-chess").projectDir = file("../bale-chess")
project(":bale-chess-app").projectDir = file("../bale-chess-app")
