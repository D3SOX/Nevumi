package me.d3sox.nevumi.releases

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.d3sox.nevumi.app.ReleaseNotifier
import me.d3sox.nevumi.system.DesktopSystem
import me.d3sox.nevumi.system.SystemNative
import me.d3sox.nevumi.system.systemService

/** Shows release notifications through the system's notification service. */
fun desktopReleaseNotifier(): ReleaseNotifier = if (DesktopSystem.current == DesktopSystem.LINUX) LinuxReleaseNotifier()
    else ReleaseNotifier { title, text -> withContext(Dispatchers.IO) { systemService { SystemNative.notify(title, text) } } }
