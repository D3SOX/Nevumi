plugins {
    alias(libs.plugins.android.test)
    alias(libs.plugins.baselineprofile)
}

android {
    namespace = "me.d3sox.nevumi.baselineprofile"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }
    defaultConfig {
        minSdk = 31
        targetSdk = 37
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    targetProjectPath = ":androidApp"
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}

// Generates on the device ANDROID_SERIAL names, an emulator with API 33 or newer, or a rooted one.
baselineProfile { useConnectedDevices = true }

dependencies {
    implementation(libs.android.test.junit)
    implementation(libs.uiautomator)
    implementation(libs.benchmark.macro.junit4)
    implementation(libs.jaudiotagger)
    constraints {
        implementation(libs.wire.runtime)
    }
}
