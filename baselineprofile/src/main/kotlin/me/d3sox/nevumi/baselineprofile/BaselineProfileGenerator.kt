package me.d3sox.nevumi.baselineprofile

import android.graphics.Rect
import androidx.benchmark.macro.MacrobenchmarkScope
import androidx.benchmark.macro.junit4.BaselineProfileRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.regex.Pattern

/** Records the code that starting Nevumi and browsing a large local library run. `./gradlew :androidApp:generateBaselineProfile` runs it. */
@RunWith(AndroidJUnit4::class)
class BaselineProfileGenerator {
    @get:Rule val rule = BaselineProfileRule()

    @Before fun seed() = seedDeviceLibrary(UiDevice.getInstance(InstrumentationRegistry.getInstrumentation()))

    @Test fun startup() = rule.collect(PACKAGE, includeInStartupProfile = true) { startToLibrary() }

    @Test fun browseLibrary() = rule.collect(PACKAGE) {
        startToLibrary()
        for (tab in listOf("Home", "Songs", "Albums", "Artists")) {
            find(By.desc(tab)).click()
            device.waitForIdle()
            flingList()
        }
        find(By.desc("Albums")).click()
        find(By.text(Pattern.compile("Album \\d+"))).click()
        find(By.desc("Play collection")).click()
        find(By.descStartsWith("Mini-player artwork")).click()
        find(By.desc("Queue")).click()
        device.waitForIdle()
        device.pressBack()
        find(By.desc("Pause")).click()
        find(By.desc("Collapse")).click()
        find(By.desc("Search")).click()
        find(By.clazz("android.widget.EditText")).text = "Song 1"
        device.waitForIdle()
        device.pressBack()
        device.pressBack()
        find(By.desc("Settings")).click()
        device.waitForIdle()
        device.pressBack()
    }
}

internal val LIBRARY_ITEM = By.text(Pattern.compile("(Song|Album|Artist) \\d+"))

private fun MacrobenchmarkScope.startToLibrary() {
    pressHome()
    startActivityAndWait()
    find(LIBRARY_ITEM)
}

internal fun MacrobenchmarkScope.find(selector: BySelector): UiObject2 =
    checkNotNull(device.wait(Until.findObject(selector), 10_000)) { "Nothing on screen matches $selector" }

/**
 * Flings the page's main list down and back up. Swipes rather than UiObject2.fling, which waits seconds for a scroll event that
 * Compose lists don't send.
 */
private fun MacrobenchmarkScope.flingList() {
    for (down in listOf(true, true, true, false)) {
        val bounds = listBounds() ?: return
        val (from, to) = (bounds.bottom - bounds.height() / 5) to (bounds.top + bounds.height() / 5)
        device.swipe(bounds.centerX(), if (down) from else to, bounds.centerX(), if (down) to else from, 5)
        device.waitForIdle()
    }
}

/** The largest scrollable's bounds. A tab that is still settling replaces its nodes, so a stale one is looked up again. */
private fun MacrobenchmarkScope.listBounds(): Rect? {
    repeat(3) {
        try {
            return device.findObjects(By.scrollable(true)).map { it.visibleBounds }.maxByOrNull { it.height() }
        } catch (_: StaleObjectException) {
            device.waitForIdle()
        }
    }
    return null
}
