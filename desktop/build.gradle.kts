import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.4.20"
    kotlin("plugin.compose") version "2.4.20"
    kotlin("plugin.serialization") version "2.4.20"
    id("org.jetbrains.compose") version "1.13.0"
    id("com.diffplug.spotless") version "8.10.3"
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    implementation("org.jetbrains.compose.ui:ui:1.13.0")
    implementation("org.jetbrains.compose.foundation:foundation:1.13.0")
    implementation("org.jetbrains.compose.material3:material3:1.13.0")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.10.0")

    // In-app playback. libvlc itself is discovered at runtime from an installed VLC, which is why
    // the built-in engine decodes with FFmpeg instead: nothing has to be installed, and a cast's
    // separate audio file is decoded together with the picture instead of as a VLC input slave.
    implementation("uk.co.caprica:vlcj:4.8.2")
    implementation("org.bytedeco:javacv:1.5.11")
    implementation("org.bytedeco:ffmpeg:7.1-1.5.11:windows-x86_64")
    implementation("org.bytedeco:ffmpeg:7.1-1.5.11:linux-x86_64")
    implementation("org.bytedeco:ffmpeg:7.1-1.5.11:macosx-x86_64")

    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:6.1.3")
}

tasks.test {
    useJUnitPlatform()
}

spotless {
    kotlin {
        target("**/*.kt", "**/*.kts")
        targetExclude("**/build/**/*.kt", "**/build/**/*.kts")
        ktlint("1.8.0")
        trimTrailingWhitespace()
        endWithNewline()
    }
}

/** Shown by the app, the installer and the Add/Remove programs entry. */
val desktopVersion = "0.6.9"

compose.desktop {
    application {
        mainClass = "app.anikku.desktop.MainKt"

        nativeDistributions {
            targetFormats(TargetFormat.Dmg, TargetFormat.Msi, TargetFormat.Deb)
            packageName = "Anikku"
            packageVersion = desktopVersion
            description = "Anikku for desktop: watch your library and casts from the Android app"
            vendor = "Anikku"

            modules(
                // JNA (used by vlcj) needs Unsafe.
                "jdk.unsupported",
                // The LAN sync server and the Google sign-in listener (com.sun.net.httpserver).
                "jdk.httpserver",
                // Progress sync talks to Drive with java.net.http.HttpClient.
                "java.net.http",
            )

            windows {
                // No administrator prompt: everything goes in the user's own profile.
                perUserInstall = true
                menuGroup = "Anikku"
                shortcut = true
                // Stable id, so installing a newer setup upgrades the previous version.
                upgradeUuid = "6F0F3C1E-2B4B-4E0E-9F3B-2C7E5D1A8B44"
                iconFile.set(project.file("icons/anikku.ico"))
            }
        }
    }
}
