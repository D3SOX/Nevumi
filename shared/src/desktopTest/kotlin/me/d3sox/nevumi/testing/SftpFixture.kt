package me.d3sox.nevumi.testing

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.api.createClientPlugin
import me.d3sox.nevumi.sftp.SftpAuthentication
import me.d3sox.nevumi.sftp.SftpProfile
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

private val fixture = testRoot.resolve(".test-environment/sftp-fixture")

/** The songs that the Navidrome server at [FIXTURE_SFTP_NAVIDROME_URL] offers. */
internal val sftpMusic: Path = testRoot.resolve(".test-environment/sftp-music")

/** Logs in to the SFTP server of scripts/test-sftp.py. */
internal fun sftpProfile(directory: Path = sftpMusic, port: Int = 14534) = SftpProfile("127.0.0.1", port, System.getProperty("user.name"),
    directory.toString(), Files.readString(fixture.resolve("fingerprint")))
internal fun sftpAuthentication() = SftpAuthentication(privateKey = Files.readString(fixture.resolve("client")))

/** A network client that cannot ask a server to scan its music while [failing] returns true. */
internal fun scanFailingHttp(failing: () -> Boolean) = HttpClient(OkHttp) {
    install(createClientPlugin("ScanFailure") {
        onRequest { request, _ -> if (failing() && request.url.build().encodedPath.endsWith("/rest/startScan.view")) throw IOException("Fixture disconnected") }
    })
}
