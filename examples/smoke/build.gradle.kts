plugins {
    kotlin("jvm") version "2.2.20"
    application
}

dependencies {
    implementation("dev.finatic:finatic-client:0.1.0")
}

kotlin { jvmToolchain(17) }

application { mainClass.set("SmokeKt") }
