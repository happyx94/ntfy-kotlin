import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.maven.publish)
    alias(libs.plugins.bcv)
}

group = "io.github.happyx94"
version = providers.gradleProperty("VERSION_NAME").getOrElse("0.1.0-SNAPSHOT")
description = "Unofficial Kotlin client for ntfy: publish notifications with actions and attachments, poll and " +
    "subscribe to topics with reconnect. OkHttp and coroutines."

kotlin {
    explicitApi()
    jvmToolchain(17)
    // Keep the kotlin-stdlib floor low for apps that pin an older Kotlin.
    coreLibrariesVersion = "2.1.21"
    compilerOptions {
        // Unique META-INF/*.kotlin_module name; the default would clash with other io.github.happyx94 libraries.
        moduleName.set("ntfy-kotlin")
        apiVersion.set(KotlinVersion.KOTLIN_2_1)
        languageVersion.set(KotlinVersion.KOTLIN_2_1)
        jvmTarget.set(JvmTarget.JVM_11)
        freeCompilerArgs.addAll("-Xjdk-release=11", "-Xsuppress-version-warnings")
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

dependencies {
    api(libs.okhttp)
    api(libs.coroutines.core)

    testImplementation(platform(libs.junit5.bom))
    testImplementation(libs.junit5.jupiter)
    testImplementation(libs.mockwebserver)
    testImplementation(libs.coroutines.test)
    testRuntimeOnly(libs.junit5.launcher)
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
    // IntegrationTest runs only when NTFY_URL points at a live server (see scripts/start_ntfy.sh).
    for (name in listOf("NTFY_URL", "NTFY_REQUIRED", "NTFY_PROTECTED_TOPIC", "NTFY_USER", "NTFY_PASS", "NTFY_TOKEN")) {
        environment(name, System.getenv(name) ?: "")
    }
}

mavenPublishing {
    publishToMavenCentral()
    if (providers.gradleProperty("signingInMemoryKey").isPresent) {
        signAllPublications()
    }
    coordinates("io.github.happyx94", "ntfy-kotlin", version.toString())
    pom {
        name.set("ntfy-kotlin")
        description.set(project.description)
        url.set("https://github.com/happyx94/ntfy-kotlin")
        inceptionYear.set("2026")
        licenses {
            license {
                name.set("The Apache Software License, Version 2.0")
                url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                distribution.set("repo")
            }
        }
        developers {
            developer {
                id.set("happyx94")
                name.set("Lu Labs (happyx94)")
                url.set("https://github.com/happyx94")
            }
        }
        organization {
            name.set("Lu Labs")
            url.set("https://github.com/happyx94")
        }
        scm {
            url.set("https://github.com/happyx94/ntfy-kotlin")
            connection.set("scm:git:git://github.com/happyx94/ntfy-kotlin.git")
            developerConnection.set("scm:git:ssh://git@github.com/happyx94/ntfy-kotlin.git")
        }
        issueManagement {
            system.set("GitHub")
            url.set("https://github.com/happyx94/ntfy-kotlin/issues")
        }
    }
}
