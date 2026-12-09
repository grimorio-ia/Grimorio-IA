package eu.kanade.tachiyomi.data.transfer

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.random.Random

class LanTransferProtocolTest {
    @Test
    fun `large chapter and APK retain their bytes over a local connection`() {
        val payloads = listOf(Random(4).nextBytes(450_000), Random(7).nextBytes(1_100_000))
        val offer = TransferOffer(
            UUID.randomUUID().toString(),
            works = listOf(TransferManga(3, "/obra", "Uma obra")),
            items = listOf(
                TransferItem(
                    listOf(TransferFile("1234-test.cbz", payloads[0].size.toLong())),
                    edition = TransferEdition.ENHANCED,
                    manga = 0,
                    chapter = TransferChapter("/cap", "Capítulo 4"),
                ),
                TransferItem(listOf(TransferFile("installer.apk", null, "application/vnd.android.package-archive"))),
            ),
        )
        val local = InetAddress.getLoopbackAddress()
        val executor = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0, 1, local).use { server ->
                server.soTimeout = 5_000
                val result = executor.submit<List<ByteArray>> {
                    server.accept().use { socket ->
                        socket.soTimeout = 5_000
                        val wire = TransferWire(socket.getInputStream(), socket.getOutputStream())
                        assertEquals(offer, wire.readOffer())
                        wire.writeStatus(0)
                        offer.items.mapIndexed { index, item ->
                            val data = ByteArrayOutputStream()
                            wire.receiveFile(item.files.single(), data) {}
                            wire.writeStatus(index + 1)
                            data.toByteArray()
                        }
                    }
                }
                Socket(local, server.localPort).use { socket ->
                    socket.soTimeout = 5_000
                    val wire = TransferWire(socket.getInputStream(), socket.getOutputStream())
                    wire.writeOffer(offer)
                    assertEquals(0, wire.readStatus())
                    offer.items.forEachIndexed { index, item ->
                        wire.sendFile(item.files.single(), payloads[index].inputStream()) {}
                        assertEquals(index + 1, wire.readStatus())
                    }
                }
                val received = result.get(5, TimeUnit.SECONDS)
                payloads.zip(received).forEach { (source, destination) -> assertArrayEquals(source, destination) }
            }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `cover thumbnails are optional for receivers that only understand the original protocol`() {
        val offer = TransferOffer(
            UUID.randomUUID().toString(),
            works = listOf(TransferManga(3, "/work", "Work", coverThumbnail = "AA==")),
            items = listOf(
                TransferItem(
                    listOf(TransferFile("chapter.cbz", 1)),
                    edition = TransferEdition.ORIGINAL,
                    manga = 0,
                    chapter = TransferChapter("/chapter", "Chapter"),
                ),
            ),
        )
        val out = ByteArrayOutputStream()
        TransferWire(ByteArrayInputStream(byteArrayOf()), out).writeOffer(offer.forReceiver(false))
        assertFalse(out.toString(Charsets.UTF_8).contains("coverThumbnail"))
        assertEquals(
            null,
            TransferWire(out.toByteArray().inputStream(), ByteArrayOutputStream()).readOffer()
                .works.single().coverThumbnail,
        )
        out.reset()
        TransferWire(ByteArrayInputStream(byteArrayOf()), out).writeOffer(offer.forReceiver(true))
        assertEquals(offer, TransferWire(out.toByteArray().inputStream(), ByteArrayOutputStream()).readOffer())
        assertThrows(IllegalArgumentException::class.java) {
            offer.copy(works = listOf(offer.works.single().copy(coverThumbnail = "x".repeat(12_001)))).validate()
        }
    }

    @Test
    fun `folder preserves the hierarchy and bytes of files with the same name`() {
        val first = byteArrayOf(1, 2)
        val second = byteArrayOf(3, 4, 5)
        val folder = TransferFolder("Leitura", listOf(listOf("A"), listOf("B"), listOf("A", "Vazia")))
        val files = listOf(
            TransferFile("Leitura.epub", first.size.toLong(), parent = listOf("A")),
            TransferFile("Leitura.epub", second.size.toLong(), parent = listOf("B")),
        )
        val offer = TransferOffer(
            UUID.randomUUID().toString(),
            items = listOf(TransferItem(files, directory = true, folder = folder)),
        )
        val output = ByteArrayOutputStream()
        val sender = TransferWire(ByteArrayInputStream(byteArrayOf()), output)
        sender.writeOffer(offer)
        sender.sendFile(files[0], first.inputStream()) {}
        sender.sendFile(files[1], second.inputStream()) {}

        val receiver = TransferWire(output.toByteArray().inputStream(), ByteArrayOutputStream())
        val received = receiver.readOffer()
        assertEquals(offer, received)
        val data = received.items.single().files.map { file ->
            ByteArrayOutputStream().apply { receiver.receiveFile(file, this) {} }.toByteArray()
        }
        assertArrayEquals(first, data[0])
        assertArrayEquals(second, data[1])
        assertEquals(folder.name, received.items.single().displayName)
    }

    @Test
    fun `an empty folder is a valid transfer item`() {
        val item = TransferItem(emptyList(), directory = true, folder = TransferFolder("Vazia", emptyList()))
        val offer = TransferOffer(UUID.randomUUID().toString(), items = listOf(item))
        assertEquals(offer, offer.validate())
    }

    @Test
    fun `folder manifests reject unsafe paths and conflicting names`() {
        val folder = TransferFolder("Leitura", listOf(listOf("A")))
        val file = TransferFile("Leitura.epub", 1, parent = listOf("A"))
        val item = TransferItem(listOf(file), directory = true, folder = folder)
        val invalid = listOf(
            item.copy(folder = folder.copy(name = "..")),
            item.copy(folder = folder.copy(subfolders = listOf(listOf("../dir")))),
            item.copy(folder = folder.copy(subfolders = listOf(listOf("B", "A")))),
            item.copy(files = listOf(file.copy(parent = listOf("B")))),
            item.copy(files = listOf(file.copy(name = ".."))),
            item.copy(files = listOf(file, file.copy(name = "LEITURA.EPUB"))),
            item.copy(files = listOf(TransferFile("a", 1))),
            item.copy(folder = folder.copy(subfolders = listOf(listOf("A"), listOf("a")))),
            item.copy(directory = false),
            item.copy(folder = null),
        )

        for (bad in invalid) {
            val offer = TransferOffer(UUID.randomUUID().toString(), items = listOf(bad))
            assertThrows(IllegalArgumentException::class.java) { offer.validate() }
        }
    }

    @Test
    fun `corrupted payload fails verification`() {
        val file = TransferFile("page.png", 4)
        val framed = encode(file, byteArrayOf(1, 2, 3, 4))
        framed[4] = 99
        assertThrows(IOException::class.java) {
            TransferWire(framed.inputStream(), ByteArrayOutputStream()).receiveFile(file, ByteArrayOutputStream()) {}
        }
    }

    @Test
    fun `an interrupted file never reports success`() {
        val file = TransferFile("large.zip", 300_000)
        val framed = encode(file, Random(5).nextBytes(300_000)).copyOf(180_000)
        assertThrows(IOException::class.java) {
            TransferWire(framed.inputStream(), ByteArrayOutputStream()).receiveFile(file, ByteArrayOutputStream()) {}
        }
    }

    @Test
    fun `changed source size aborts transmission`() {
        assertThrows(IOException::class.java) { encode(TransferFile("photo.jpg", 4), byteArrayOf(1, 2, 3)) }
        assertThrows(IOException::class.java) { encode(TransferFile("photo.jpg", 2), byteArrayOf(1, 2, 3)) }
    }

    @Test
    fun `empty generic files can be copied intact`() {
        val file = TransferFile("empty.txt", 0)
        val framed = encode(file, byteArrayOf())
        val saved = ByteArrayOutputStream()
        TransferWire(framed.inputStream(), ByteArrayOutputStream()).receiveFile(file, saved) {}
        assertEquals(0, saved.size())
    }

    @Test
    fun `only a supported and safe manifest can be accepted`() {
        val good =
            TransferOffer(
                UUID.randomUUID().toString(),
                items = listOf(TransferItem(listOf(TransferFile("safe.pdf", 4)))),
            )
        assertEquals(good, good.validate())
        assertThrows(IllegalArgumentException::class.java) { good.copy(version = 2).validate() }
        for (name in listOf("../secret", "..", "a\\b", "C:private", "a\nb")) {
            val invalid = good.copy(items = listOf(TransferItem(listOf(TransferFile(name, 4)))))
            assertThrows(IllegalArgumentException::class.java) { invalid.validate() }
        }
        val invalid = good.copy(items = listOf(TransferItem(listOf(TransferFile("x", -1)))))
        assertThrows(IllegalArgumentException::class.java) { invalid.validate() }
    }

    @Test
    fun `oversized manifest length is rejected before allocation`() {
        assertThrows(IOException::class.java) {
            TransferWire(
                byteArrayOf(0x7f, 0xff.toByte(), 0xff.toByte(), 0xff.toByte()).inputStream(),
                ByteArrayOutputStream(),
            )
                .readOffer()
        }
    }

    @Test
    fun `pairing code pins the peer certificate and carries a separate secret`() {
        val certificate = byteArrayOf(1, 2, 3, 4)
        val receiver = TransferPairing.create(certificate)
        val sender = checkNotNull(TransferPairing.parse(receiver.displayCode.lowercase()))
        assertTrue(sender.matchesCertificate(certificate))
        assertFalse(sender.matchesCertificate(byteArrayOf(1, 2, 3, 5)))
        assertTrue(receiver.matchesSecret(sender.secret))
        assertFalse(receiver.matchesSecret(sender.secret.dropLast(1)))
        assertEquals(null, TransferPairing.parse("123"))
        assertNotNull(TransferPairing.parse(receiver.displayCode.replace('-', ' ')))
    }

    private fun encode(file: TransferFile, contents: ByteArray): ByteArray {
        val output = ByteArrayOutputStream()
        TransferWire(ByteArrayInputStream(byteArrayOf()), output).sendFile(file, contents.inputStream()) {}
        return output.toByteArray()
    }
}
