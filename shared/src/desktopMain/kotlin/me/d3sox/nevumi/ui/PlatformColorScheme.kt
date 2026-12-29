package me.d3sox.nevumi.ui

import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import com.materialkolor.PaletteStyle
import com.materialkolor.dynamicColorScheme
import com.materialkolor.dynamiccolor.ColorSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import me.d3sox.nevumi.system.DesktopSystem
import me.d3sox.nevumi.system.SystemNative
import me.d3sox.nevumi.system.systemValue
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.messages.DBusSignal
import org.freedesktop.dbus.types.Variant

@Composable
internal actual fun platformSystemBars(dark: Boolean) = Unit

@Composable
internal actual fun platformColorScheme(dark: Boolean): ColorScheme? {
    val accent by produceState<Color?>(null) {
        if (DesktopSystem.current == DesktopSystem.LINUX) portalAccents().collect { value = it }
        else while (currentCoroutineContext().isActive) {
            value = withContext(Dispatchers.IO) { nativeAccent() }
            delay(5_000)
        }
    }
    return remember(accent, dark) {
        accent?.let { dynamicColorScheme(seedColor = it, isDark = dark,
            style = PaletteStyle.Expressive, specVersion = ColorSpec.SpecVersion.SPEC_2025) }
    }
}

private fun nativeAccent(): Color? = systemValue { SystemNative.accentColor() }?.takeIf { it >= 0 }?.let { Color(0xFF000000 or it.toLong()) }

@DBusInterfaceName("org.freedesktop.portal.Settings")
interface PortalSettings : DBusInterface {
    @Suppress("FunctionName")
    fun ReadOne(namespace: String, key: String): Variant<*>
    class SettingChanged(path: String, val namespace: String, val key: String, val value: Variant<*>) : DBusSignal(path, namespace, key, value)
}

/** The desktop's accent colour and each change of it, or null without one; [address] overrides the session bus in tests. */
internal fun portalAccents(address: String? = null): Flow<Color?> = callbackFlow {
    (address?.let(DBusConnectionBuilder::forAddress) ?: DBusConnectionBuilder.forSessionBus()).withShared(false).build().use { connection ->
        connection.addSigHandler(PortalSettings.SettingChanged::class.java) { signal ->
            if (signal.namespace == APPEARANCE && signal.key == ACCENT) trySend(accentColor(signal.value))
        }
        send(accentColor(connection.getRemoteObject("org.freedesktop.portal.Desktop", "/org/freedesktop/portal/desktop", PortalSettings::class.java)
            .ReadOne(APPEARANCE, ACCENT)))
        awaitClose()
    }
}.retryWhen { _, _ -> emit(null); delay(30_000); true }.flowOn(Dispatchers.IO)

/** Red, green and blue from 0 to 1; values outside that range mean that no accent is set. */
private fun accentColor(value: Variant<*>): Color? {
    val rgb = (value.value as? Array<*>)?.map { (it as? Double)?.takeIf { part -> part in 0.0..1.0 } ?: return null }
    return if (rgb?.size == 3) Color(rgb[0].toFloat(), rgb[1].toFloat(), rgb[2].toFloat()) else null
}

private const val APPEARANCE = "org.freedesktop.appearance"
private const val ACCENT = "accent-color"
