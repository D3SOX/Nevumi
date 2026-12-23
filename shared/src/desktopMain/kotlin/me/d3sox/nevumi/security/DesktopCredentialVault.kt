package me.d3sox.nevumi.security

import me.d3sox.nevumi.system.DesktopSystem
import java.io.File

/** The system's store for passwords and keys. Windows encrypts them into files below [dataDirectory]. */
fun desktopCredentialVault(dataDirectory: File): CredentialVault = when (DesktopSystem.current) {
    DesktopSystem.LINUX -> SecretServiceVault()
    DesktopSystem.WINDOWS -> WindowsVault(File(dataDirectory, "credentials"))
    DesktopSystem.MACOS -> KeychainVault()
}
