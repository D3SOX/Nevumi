package me.d3sox.nevumi

import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.service.media.MediaBrowserService
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class AndroidManifestTest {
    @Test fun panoCanDiscoverNevumiUsingThePublicMediaBrowserServiceIntent() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val services = context.packageManager.queryIntentServices(Intent(MediaBrowserService.SERVICE_INTERFACE).setPackage(context.packageName), 0)
        assertTrue(services.any { it.serviceInfo.name == PlaybackService::class.java.name && it.serviceInfo.exported })
        val permissions = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty()
        assertFalse("Artwork animation must not request microphone access", "android.permission.RECORD_AUDIO" in permissions)
    }

    @Test fun startupUsesPlatformEmojiWithoutAutomaticallyStartingADownloadableFontProvider() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        @Suppress("DEPRECATION")
        val provider = context.packageManager.getProviderInfo(ComponentName(context.packageName, "androidx.startup.InitializationProvider"),
            PackageManager.GET_META_DATA)
        assertFalse(provider.metaData?.containsKey("androidx.emoji2.text.EmojiCompatInitializer") == true)
    }
}
