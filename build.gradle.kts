import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.5.0"
    id("com.vanniktech.maven.publish") version "0.34.0"
}

kotlin {
    jvmToolchain(17)
    // Generated code (apis, models, infrastructure) is its own source root; same packages as before.
    sourceSets.named("main") { kotlin.srcDir("src/generated/kotlin") }
    compilerOptions {
        // Java 11 bytecode: consumable by Android (AGP 8) and any JVM 11+.
        jvmTarget.set(JvmTarget.JVM_11)
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

dependencies {
    api("com.squareup.okhttp3:okhttp:5.1.0")
    implementation("com.squareup.moshi:moshi-kotlin:1.15.2")
    implementation("com.squareup.moshi:moshi-adapters:1.15.2")
    implementation(kotlin("reflect"))

    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testImplementation("com.squareup.okhttp3:mockwebserver3:5.1.0")
}

tasks.test {
    useJUnitPlatform()
}

mavenPublishing {
    coordinates("dev.finatic", "finatic-client", version.toString())
    publishToMavenCentral()
    // Signing is configured only when the release workflow provides a key.
    if (providers.gradleProperty("signingInMemoryKey").isPresent) {
        signAllPublications()
    }
    pom {
        name.set("Finatic Client SDK (Kotlin)")
        description.set("Finatic mobile client SDK for Kotlin (Android, JVM): session-based, no API keys.")
        url.set("https://github.com/FinaticORG/FinaticClientSDK-Kotlin")
        licenses {
            license {
                name.set("Apache-2.0")
                url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                distribution.set("repo")
            }
        }
        developers {
            developer {
                id.set("finatic")
                name.set("Finatic")
                url.set("https://finatic.dev")
            }
        }
        scm {
            url.set("https://github.com/FinaticORG/FinaticClientSDK-Kotlin")
            connection.set("scm:git:https://github.com/FinaticORG/FinaticClientSDK-Kotlin.git")
            developerConnection.set("scm:git:ssh://git@github.com/FinaticORG/FinaticClientSDK-Kotlin.git")
        }
    }
}
