package me.d3sox.nevumi.security

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.d3sox.nevumi.system.SystemNative
import me.d3sox.nevumi.system.systemService
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** Windows: files in [directory] encrypted for this Windows account. Credential Manager cannot hold secrets over 2.5 KB, such as sync keys. */
class WindowsVault(private val directory: File) : CredentialVault {
    override suspend fun save(key: String, secret: String) = withContext(Dispatchers.IO) {
        directory.mkdirs()
        val staged = Files.createTempFile(directory.toPath(), "", ".part")
        try {
            Files.write(staged, systemService { SystemNative.protect(secret.encodeToByteArray()) })
            Files.move(staged, file(key).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { Files.deleteIfExists(staged) }
        Unit
    }
    override suspend fun read(key: String): String? = withContext(Dispatchers.IO) {
        file(key).takeIf { it.isFile }?.let { systemService { SystemNative.unprotect(it.readBytes()) }.decodeToString() }
    }
    override suspend fun delete(key: String) = withContext(Dispatchers.IO) { Files.deleteIfExists(file(key).toPath()); Unit }

    private fun file(key: String) = File(directory, MessageDigest.getInstance("SHA-256").digest(key.encodeToByteArray())
        .joinToString("") { "%02x".format(it) })
}
