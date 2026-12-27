plugins {
    kotlin("jvm") version "2.5.0"
    application
}

dependencies {
    implementation("dev.finatic:finatic-client:0.10.0")
}

kotlin { jvmToolchain(17) }

application { mainClass.set("SmokeKt") }
