import javax.inject.Inject
import org.gradle.process.ExecOperations

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.baselineprofile)
}

android {
    namespace = "me.d3sox.nevumi"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }
    ndkVersion = "30.0.16248370"
    defaultConfig {
        applicationId = "me.d3sox.nevumi"
        minSdk = 31
        targetSdk = 37
        versionCode = 46
        versionName = providers.gradleProperty("appVersion").get()
        manifestPlaceholders["appLabel"] = "Nevumi"
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        externalNativeBuild { cmake { arguments += listOf("-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON", "-DANDROID_STL=c++_shared") } }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        testInstrumentationRunnerArguments["clearPackageData"] = "true"
        testInstrumentationRunnerArguments["notAnnotation"] = "me.d3sox.nevumi.ColdStartupCheck"
    }
    buildFeatures { compose = true }
    packaging.resources.merges += "META-INF/LICENSE.md"
    signingConfigs.create("development") {
        storeFile = rootProject.file("packaging/development.keystore")
        storePassword = "android"
        keyAlias = "androiddebugkey"
        keyPassword = "android"
    }
    externalNativeBuild { cmake { path = rootProject.file("native/CMakeLists.txt"); version = "4.4.5" } }
    buildTypes {
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        create("performance") {
            initWith(getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "release"
        }
        create("development") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".dev"
            versionNameSuffix = "-dev"
            signingConfig = signingConfigs.getByName("development")
            manifestPlaceholders["appLabel"] = "Nevumi dev"
            matchingFallbacks += "debug"
        }
    }
    testOptions { execution = "ANDROIDX_TEST_ORCHESTRATOR" }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}

// Every build, including F-Droid's, uses the committed profiles in src/main/generated; only generateBaselineProfile replaces them.
// R8 also places the classes the startup profile lists first in the dex files, so starting the app loads fewer pages.
baselineProfile {
    mergeIntoMain = true
    dexLayoutOptimization = true
}

abstract class TailscaleLibraries : DefaultTask() {
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) abstract val source: DirectoryProperty
    @get:InputFile @get:PathSensitive(PathSensitivity.RELATIVE) abstract val script: RegularFileProperty
    @get:Internal abstract val ndk: DirectoryProperty
    @get:Input abstract val abis: ListProperty<String>
    @get:OutputDirectory abstract val output: DirectoryProperty
    @get:OutputDirectory abstract val licenses: DirectoryProperty
    @get:Inject abstract val exec: ExecOperations

    @TaskAction fun build() {
        for ((index, abi) in abis.get().withIndex()) exec.exec {
            commandLine(listOf("python3", script.get().asFile, "--android-abi", abi, "--ndk", ndk.get().asFile,
                "--output", output.get().dir(abi).asFile) + if (index == 0) listOf("--licenses", licenses.get().asFile) else emptyList())
        }
    }
}

val tailscaleLibraries = tasks.register<TailscaleLibraries>("tailscaleLibraries") {
    source.set(rootProject.layout.projectDirectory.dir("native/tailscale"))
    script.set(rootProject.layout.projectDirectory.file("scripts/build-tailscale.py"))
    ndk.set(androidComponents.sdkComponents.ndkDirectory)
    abis.set(listOf("arm64-v8a", "x86_64"))
    output.set(layout.buildDirectory.dir("generated/tailscale/jniLibs"))
    licenses.set(layout.buildDirectory.dir("generated/tailscale/assets"))
}
androidComponents.onVariants { variant ->
    variant.sources.jniLibs?.addGeneratedSourceDirectory(tailscaleLibraries, TailscaleLibraries::output)
    // The APK carries the Go dependencies' license notices, as the Linux packages do.
    variant.sources.assets?.addGeneratedSourceDirectory(tailscaleLibraries, TailscaleLibraries::licenses)
}

dependencies {
    implementation(project(":shared"))
    implementation(libs.activity.compose)
    implementation(libs.startup.runtime)
    implementation(libs.glance.appwidget)
    // Glance renders widgets through WorkManager; the 2.7 release it pulls in lets R8 strip the input merger constructor.
    implementation(libs.work.runtime)
    implementation(libs.compose.runtime)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.session)
    implementation(libs.ktor.client.okhttp)
    implementation(libs.coroutines)
    implementation(libs.profileinstaller)
    constraints {
        implementation(libs.navigationevent)
    }
    baselineProfile(project(":baselineprofile"))
    androidTestImplementation(libs.android.test.runner)
    androidTestImplementation(libs.android.test.core)
    androidTestImplementation(libs.android.test.junit)
    androidTestImplementation(libs.coroutines)
    androidTestImplementation(libs.compose.ui.test.junit4)
    androidTestImplementation(libs.ktor.client.okhttp)
    androidTestImplementation(libs.jaudiotagger)
    androidTestUtil(libs.android.test.orchestrator)
}
