plugins {
    id("com.android.application")
    kotlin("android")
}

android {
    namespace = "dev.finatic.example"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.finatic.example"
        minSdk = 24
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
    }

    compileOptions {
        // The SDK's JSON layer references java.time; desugaring makes that safe below API 26.
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin { jvmToolchain(17) }

dependencies {
    implementation("dev.finatic:finatic-client:0.10.0")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
}
