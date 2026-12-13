pluginManagement {
    repositories {
        google()
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "finatic-android-example"
include(":app")
// Consume the SDK from this checkout (a real app uses dev.finatic:finatic-client from Maven Central).
includeBuild("../..")
