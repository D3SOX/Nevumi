package me.d3sox.nevumi.baselineprofile

import androidx.benchmark.macro.BaselineProfileMode
import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.StartupTimingMetric
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Compares cold starts with and without the baseline profile. Run it with `./gradlew :baselineprofile:connectedBenchmarkReleaseAndroidTest`. */
@RunWith(AndroidJUnit4::class)
class StartupBenchmark {
    @get:Rule val rule = MacrobenchmarkRule()

    @Before fun seed() = seedDeviceLibrary(UiDevice.getInstance(InstrumentationRegistry.getInstrumentation()))

    @Test fun startupWithoutProfile() = startup(CompilationMode.None())

    @Test fun startupWithProfile() = startup(CompilationMode.Partial(BaselineProfileMode.Require))

    private fun startup(mode: CompilationMode) = rule.measureRepeated(PACKAGE, listOf(StartupTimingMetric()), mode,
        StartupMode.COLD, iterations = 10, setupBlock = { pressHome() }) {
        startActivityAndWait()
        find(LIBRARY_ITEM)
    }
}
