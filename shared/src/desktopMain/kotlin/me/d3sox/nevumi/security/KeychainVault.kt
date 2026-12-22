package me.d3sox.nevumi.security

import java.util.Base64

/**
 * macOS: the login keychain through Apple's security tool. Nevumi is not signed with a developer certificate, so items it stored
 * itself would ask for the keychain password again after every update.
 */
class KeychainVault(private val service: String = "me.d3sox.nevumi", private val command: String = "/usr/bin/security") : CachedCredentialVault() {
    override suspend fun store(key: String, secret: String) {
        // Read from standard input, so other processes cannot see the secret among the arguments. Base64 needs no quoting.
        val line = "add-generic-password -U -s \"$service\" -a \"${account(key)}\" -w \"${Base64.getEncoder().encodeToString(secret.encodeToByteArray())}\"\n"
        check(line.length < MAX_COMMAND) { "This password is too long for the keychain" }
        val (code, _, errors) = execute(listOf(command, "-i"), line)
        // The interactive mode reports a failed command only as text.
        check(code == 0 && errors.isBlank()) { "Could not save the password in the keychain" }
    }
    override suspend fun lookup(key: String): String? {
        val (code, output, _) = execute(listOf(command, "find-generic-password", "-s", service, "-a", account(key), "-w"))
        check(code == 0 || code == NOT_FOUND) { "Unlock the keychain and try again" }
        return if (code == 0) Base64.getDecoder().decode(output.trim()).decodeToString() else null
    }
    override suspend fun remove(key: String) {
        val (code, _, _) = execute(listOf(command, "delete-generic-password", "-s", service, "-a", account(key)))
        check(code == 0 || code == NOT_FOUND) { "Could not remove the saved password" }
    }
    private fun account(key: String) = key.also { require(it.none { character -> character in "\"\\\r\n" }) { "Invalid credential name" } }

    private companion object {
        /** errSecItemNotFound, as the tool's exit code. */
        const val NOT_FOUND = 44
        /** The tool cuts longer lines. */
        const val MAX_COMMAND = 4_096
    }
}
