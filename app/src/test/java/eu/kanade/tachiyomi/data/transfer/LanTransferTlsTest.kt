package eu.kanade.tachiyomi.data.transfer

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket

class LanTransferTlsTest {
    @TempDir lateinit var fixture: Path

    @Test
    fun `paired TLS resumes from the saved item when its acknowledgement is lost`() {
        val (key, certificate) = credentials()
        val pairing = TransferPairing.create(certificate.encoded)
        val payloads = listOf(byteArrayOf(1, 2, 3), byteArrayOf(4, 5, 6))
        val offer = TransferOffer(
            UUID.randomUUID().toString(),
            items = listOf("one.pdf", "two.zip").map { TransferItem(listOf(TransferFile(it, 3))) },
        )
        val receipt = TransferReceipt(offer)
        val address = InetAddress.getLoopbackAddress()
        val executor = Executors.newSingleThreadExecutor()
        try {
            transferServerTls(key, certificate).serverSocketFactory.createServerSocket(0, 1, address).use { server ->
                server.soTimeout = 10_000
                val saved = executor.submit<List<ByteArray>> {
                    List(2) { attempt ->
                        (server.accept() as SSLSocket).use { socket ->
                            val wire = socket.transferWire()
                            assertTrue(pairing.matchesSecret(wire.readSecret()))
                            wire.writeStatus(0)
                            val next = checkNotNull(receipt.resume(wire.readOffer()))
                            assertEquals(attempt, next)
                            wire.writeStatus(next)
                            val output = ByteArrayOutputStream()
                            wire.receiveFile(offer.items[next].files.single(), output) {}
                            receipt.confirm(next, output.size().toLong(), saved = true)
                            if (attempt == 1) wire.writeStatus(receipt.next)
                            output.toByteArray()
                        }
                    }
                }
                val endpoint = InetSocketAddress(address, server.localPort)
                for (attempt in 0..1) {
                    transferClientTls(Socket(address, server.localPort), endpoint, pairing).use { socket ->
                        val wire = socket.transferWire()
                        wire.writeSecret(pairing.secret)
                        assertEquals(0, wire.readStatus())
                        wire.writeOffer(offer)
                        val next = wire.readStatus()
                        assertEquals(attempt, next)
                        wire.sendFile(offer.items[next].files.single(), payloads[next].inputStream()) {}
                        if (attempt == 0) {
                            assertThrows(IOException::class.java) { wire.readStatus() }
                        } else {
                            assertEquals(2, wire.readStatus())
                        }
                    }
                }
                saved.get(10, TimeUnit.SECONDS).zip(payloads).forEach { (actual, expected) ->
                    assertArrayEquals(expected, actual)
                }
                assertEquals(2, receipt.next)
                assertEquals(6L, receipt.bytes)
                assertEquals(null, receipt.resume(offer.copy(id = UUID.randomUUID().toString())))
            }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `TLS rejects a different receiver before sending the file list`() {
        val (key, certificate) = credentials()
        val incorrect = TransferPairing.create(byteArrayOf(9, 1, 7))
        val address = InetAddress.getLoopbackAddress()
        val executor = Executors.newSingleThreadExecutor()
        try {
            transferServerTls(key, certificate).serverSocketFactory.createServerSocket(0, 1, address).use { server ->
                server.soTimeout = 10_000
                val peerClosed = executor.submit {
                    (server.accept() as SSLSocket).use {
                        assertThrows(IOException::class.java) { it.transferWire() }
                    }
                }
                val endpoint = InetSocketAddress(address, server.localPort)
                transferClientTls(Socket(address, server.localPort), endpoint, incorrect).use {
                    assertThrows(SSLHandshakeException::class.java) { it.transferWire() }
                }
                peerClosed.get(10, TimeUnit.SECONDS)
            }
        } finally {
            executor.shutdownNow()
        }
    }

    private fun credentials(): Pair<PrivateKey, X509Certificate> {
        val storePath = fixture.resolve("test.pkcs12")
        val bin = Path.of(System.getProperty("java.home"), "bin")
        val keytool = bin.resolve("keytool").takeIf(Files::exists) ?: bin.resolve("keytool.exe")
        val password = "fixture-only"
        val output = fixture.resolve("keytool.log").toFile()
        val process = ProcessBuilder(
            keytool.toString(), "-genkeypair", "-alias", "fixture", "-dname", "CN=Wifi transfer test", "-keyalg", "EC",
            "-validity", "2", "-storetype", "PKCS12", "-keystore", storePath.toString(), "-storepass", password,
        ).redirectErrorStream(true).redirectOutput(output).start()
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            error("Timed out generating TLS fixture")
        }
        check(process.exitValue() == 0) { output.readText() }
        val store = KeyStore.getInstance("PKCS12")
        Files.newInputStream(storePath).use { store.load(it, password.toCharArray()) }
        return (store.getKey("fixture", password.toCharArray()) as PrivateKey) to
            (store.getCertificate("fixture") as X509Certificate)
    }
}
