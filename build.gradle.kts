import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.2.20"
    id("com.vanniktech.maven.publish") version "0.34.0"
}

kotlin {
    jvmToolchain(17)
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
    implementation("org.jetbrains.kotlin:kotlin-reflect:2.2.20")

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
                name.set("Finatic Proprietary License")
                url.set("https://github.com/FinaticORG/FinaticClientSDK-Kotlin/blob/main/LICENSE")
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
