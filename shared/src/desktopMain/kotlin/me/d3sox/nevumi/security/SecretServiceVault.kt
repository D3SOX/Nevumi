package me.d3sox.nevumi.security

import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Linux: the desktop's Secret Service, such as GNOME Keyring or KWallet, through secret-tool. */
class SecretServiceVault(private val applicationId: String = "me.d3sox.nevumi", cacheFor: Duration = 15.seconds,
    keepFoundFor: Duration = 10.minutes, private val command: String = "secret-tool") : CachedCredentialVault(cacheFor, keepFoundFor) {
    override suspend fun store(key: String, secret: String) {
        val (code, _) = execute(listOf(command, "store", "--label=Nevumi", "application", applicationId, "profile", key), secret)
        check(code == 0) { "Could not save the password in the desktop credential store" }
    }
    override suspend fun lookup(key: String): String? {
        val (code, output, errors) = execute(listOf(command, "lookup", "application", applicationId, "profile", key))
        // secret-tool exits with 1 both for a missing secret and for errors such as a locked keyring; only errors print its
        // "secret-tool: " message, while GLib warnings can appear either way.
        check(code == 0 || code == 1 && errors.lineSequence().none { it.startsWith("secret-tool: ") }) {
            "Could not open the desktop credential store"
        }
        // A keyring that stays locked, such as after a dismissed unlock prompt, also ends the lookup silently. Searching without
        // unlocking still lists a locked item, so a secret that exists but could not be read is not mistaken for a missing one.
        if (code == 1) {
            // An empty search succeeds; a failed one exits with 1, so only a successful search without items means missing.
            val (searched, found, _) = execute(listOf(command, "search", "application", applicationId, "profile", key))
            check(searched == 0 && found.lineSequence().none { it.startsWith("[") }) {
                "Unlock the desktop credential store and try again"
            }
        }
        // secret-tool adds a newline only when writing to a terminal, so the output is the stored secret.
        return output.takeIf { code == 0 }
    }
    override suspend fun remove(key: String) {
        val (code, _) = execute(listOf(command, "clear", "application", applicationId, "profile", key))
        check(code == 0 || code == 1) { "Could not remove the saved password" }
    }
}
