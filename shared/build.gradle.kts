plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.android.multiplatform)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.ksp)
}

val generateAppVersion = tasks.register("generateAppVersion") {
    val appVersion = providers.gradleProperty("appVersion")
    val output = layout.buildDirectory.dir("generated/appVersion")
    inputs.property("appVersion", appVersion)
    outputs.dir(output)
    doLast {
        output.get().file("me/d3sox/nevumi/ui/AppVersion.desktop.kt").asFile.apply {
            parentFile.mkdirs()
            writeText("""
                package me.d3sox.nevumi.ui

                import androidx.compose.runtime.Composable

                @Composable
                internal actual fun appVersion(): String = "${appVersion.get()}"

                const val NEVUMI_VERSION = "${appVersion.get()}"
            """.trimIndent() + "\n")
        }
    }
}

kotlin {
    jvmToolchain(21)
    android {
        namespace = "me.d3sox.nevumi.shared"
        compileSdk {
            version = release(37) { minorApiLevel = 1 }
        }
        minSdk = 31
        withHostTest {}
        androidResources { enable = true }
    }
    jvm("desktop")
    sourceSets {
        commonMain.dependencies {
            implementation(libs.coroutines)
            implementation(libs.serialization.json)
            implementation(libs.serialization.json.okio)
            implementation(libs.compose.runtime)
            implementation(libs.compose.foundation)
            implementation(libs.compose.ui)
            implementation(compose.components.resources)
            implementation(libs.material3)
            implementation(libs.graphics.shapes)
            implementation(compose.materialIconsExtended)
            implementation(libs.reorderable)
            implementation(libs.material.kolor.get().copy()) {
                // MaterialKolor declares an alpha version; use the app's stable Material 3.
                exclude(group = "org.jetbrains.compose.material3", module = "material3")
            }
            implementation(libs.room.runtime)
            implementation(libs.sqlite.bundled)
            implementation(libs.ktor.client.core)
            implementation(libs.okio)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.ktor.client.mock)
            implementation(libs.compose.ui.test)
        }
        getByName("androidMain") {
            kotlin.srcDir("src/jvmMain/kotlin")
            dependencies {
                implementation(libs.ktor.client.okhttp)
                implementation(libs.jaudiotagger)
                implementation(libs.newpipe.extractor)
                implementation(libs.sshj)
                implementation(libs.bouncycastle.provider)
                implementation(libs.bouncycastle.pkix)
                implementation(libs.activity.compose)
                implementation(libs.camera.camera2)
                implementation(libs.camera.lifecycle)
                implementation(libs.camera.view)
                implementation(libs.zxing.core)
                implementation(libs.media3.exoplayer)
                implementation(libs.media3.datasource.okhttp)
                implementation(libs.media3.session)
            }
        }
        getByName("desktopMain") {
            kotlin.srcDir(generateAppVersion)
            kotlin.srcDir("src/jvmMain/kotlin")
            dependencies {
                implementation(compose.desktop.currentOs)
                implementation(libs.ktor.client.okhttp)
                implementation(libs.jna)
                implementation(libs.zxing.core)
                api(libs.dbus.core)
                implementation(libs.dbus.unix)
                implementation(libs.jaudiotagger)
                implementation(libs.newpipe.extractor)
                implementation(libs.sshj)
                implementation(libs.bouncycastle.provider)
                implementation(libs.bouncycastle.pkix)
            }
        }
    }
}

dependencies {
    add("kspAndroid", libs.room.compiler)
    add("kspDesktop", libs.room.compiler)
}

ksp { arg("room.schemaLocation", "$projectDir/schemas") }

compose.resources { packageOfResClass = "me.d3sox.nevumi.resources" }

/** The songs of scripts/test-navidrome.py, for tests that run without its server. */
val testMusic = tasks.register<Copy>("testMusic") {
    val names = mapOf("fixture.flac" to "01 Northern Light.flac", "fixture.mp3" to "02 Long Way Home.mp3", "fixture.wav" to "03 Night Walk.wav")
    from(rootProject.file("androidApp/src/androidTest/assets")) { include(names.keys) }
    rename { names.getValue(it) }
    into(rootProject.file(".test-environment/music/Fixture Artist/Fixture Album"))
}

val visualizerNative = tasks.register<Exec>("buildVisualizerNative") {
    inputs.property("buildType", providers.environmentVariable("NEVUMI_NATIVE_BUILD_TYPE").orElse("Release"))
    inputs.dir(rootProject.file("native"))
    inputs.file(rootProject.file("scripts/build-visualizer.py"))
    inputs.file(rootProject.file("scripts/build-tailscale.py"))
    inputs.file(rootProject.file("scripts/build_mpv.py"))
    outputs.dir(layout.buildDirectory.dir("runtime/native"))
    environment("JAVA_HOME", javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) }.get().metadata.installationPath.asFile.absolutePath)
    commandLine("python3", rootProject.file("scripts/build-visualizer.py"), "--output", layout.buildDirectory.dir("runtime/native").get().asFile)
}

tasks.withType<Test>().configureEach {
    systemProperty("nevumi.testRoot", rootDir.absolutePath)
    if (name == "desktopTest") {
        dependsOn(visualizerNative)
        val runtime = layout.buildDirectory.dir("runtime").get().asFile
        // Windows and macOS builds bundle mpv and FFmpeg, which the app only looks for in its resources.
        if (org.gradle.internal.os.OperatingSystem.current().isLinux) systemProperty("java.library.path", runtime.resolve("native").absolutePath)
        else systemProperty("compose.application.resources.dir", runtime.absolutePath)
        if (providers.gradleProperty("portableTests").isPresent) {
            dependsOn(testMusic)
            // Tests compare temporary folders with real paths. macOS reaches its folder through a link, and Windows can shorten its name.
            systemProperty("java.io.tmpdir", File(System.getProperty("java.io.tmpdir")).canonicalPath)
            // What can differ between desktop systems. Other UI and controller tests run the same code everywhere.
            listOf("artwork", "backup", "downloads", "library", "playback", "playlists", "security", "soundcloud", "storage", "sync", "system",
                "visualizer", "youtube").forEach { filter.includeTestsMatching("me.d3sox.nevumi.$it.*") }
            listOf("AppShortcutsUiTest", "DesktopCamerasTest", "PairingCameraUiTest").forEach { filter.includeTestsMatching("*.$it") }
            // Windows and macOS runners have no servers of scripts/ci-tests.sh, no desktop services of Linux and no sound card.
            val needs = Regex("""\.test-environment(?!(/|", ")music\b)|fixtureNavidrome|FIXTURE_|sftpProfile|MpvPlaybackEngine\(\)|127\.0\.0\.1:145|freedesktop|SecretServiceVault\(|"(pactl|/bin/sh|bash|mkfifo)"|#!/bin/sh""")
            fileTree("src/desktopTest/kotlin").filter { needs.containsMatchIn(it.readText()) }
                .forEach { filter.excludeTestsMatching("*.${it.nameWithoutExtension}") }
        }
        System.getenv("LD_LIBRARY_PATH")?.let { systemProperty("jna.library.path", it) }
        // Tests use the X display they run on. With Wayland in sight, windows open on the real desktop instead, and screenshots wait
        // for someone to answer its permission dialog.
        environment.remove("WAYLAND_DISPLAY")
    }
}

tasks.register<JavaExec>("pairedFixture") {
    maxHeapSize = "256m"
    val compilation = kotlin.targets.getByName("desktop").compilations.getByName("test")
    dependsOn(compilation.compileTaskProvider)
    classpath(compilation.output.allOutputs, compilation.runtimeDependencyFiles)
    mainClass.set("me.d3sox.nevumi.sync.PairedFixtureKt")
    args(rootProject.file(".test-environment/paired-fixture").absolutePath)
}
