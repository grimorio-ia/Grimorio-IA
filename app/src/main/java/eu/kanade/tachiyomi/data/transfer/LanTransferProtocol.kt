package eu.kanade.tachiyomi.data.transfer

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.Normalizer
import java.util.Locale
import java.util.UUID

@Serializable
internal enum class TransferEdition { FILE, ORIGINAL, ENHANCED }

@Serializable
internal data class TransferManga(
    val source: Long,
    val url: String,
    val title: String,
    val author: String? = null,
    val artist: String? = null,
    val description: String? = null,
    val coverThumbnail: String? = null,
)

@Serializable
internal data class TransferChapter(
    val url: String,
    val title: String,
    val scanlator: String? = null,
    val number: Double = -1.0,
    val order: Long = 0,
)

@Serializable
internal data class TransferFile(
    val name: String,
    val bytes: Long?,
    val mime: String? = null,
    val parent: List<String> = emptyList(),
)

@Serializable
internal data class TransferFolder(val name: String, val subfolders: List<List<String>>)

@Serializable
internal data class TransferItem(
    val files: List<TransferFile>,
    val edition: TransferEdition = TransferEdition.FILE,
    val manga: Int? = null,
    val chapter: TransferChapter? = null,
    val directory: Boolean = false,
    val folder: TransferFolder? = null,
) {
    val displayName get() = folder?.name ?: chapter?.title ?: files.first().name
}

@Serializable
internal data class TransferOffer(
    val id: String,
    val version: Int = 1,
    val works: List<TransferManga> = emptyList(),
    val items: List<TransferItem>,
) {
    val knownBytes get() = items.sumOf { item -> item.files.sumOf { it.bytes ?: 0 } }
    val hasUnknownSize get() = items.any { item -> item.files.any { it.bytes == null } }

    fun forReceiver(supportsCoverThumbnails: Boolean): TransferOffer {
        if (supportsCoverThumbnails || works.none { it.coverThumbnail != null }) return this
        return copy(works = works.map { it.copy(coverThumbnail = null) })
    }

    fun validate(): TransferOffer {
        require(version == 1 && runCatching { UUID.fromString(id).toString() }.getOrNull() == id)
        require(items.isNotEmpty() && items.size <= 10_000 && works.size <= items.size)
        require(items.sumOf { it.files.size.toLong() } <= MAX_TRANSFER_FILES)
        require(items.sumOf { it.folder?.subfolders?.size?.toLong() ?: 0L } <= MAX_TRANSFER_FOLDERS)
        require(works.all { it.title.isNotBlank() && it.title.length <= 500 && it.url.length in 1..4096 })
        require(works.all { it.coverThumbnail == null || it.coverThumbnail.length in 1..MAX_TRANSFER_COVER_CHARS })
        require(works.sumOf { it.coverThumbnail?.length ?: 0 } <= MAX_TRANSFER_COVERS_TOTAL_CHARS)
        for (item in items) {
            val folder = item.folder
            if (folder == null) {
                require(item.files.isNotEmpty() && (item.directory || item.files.size == 1))
                require(item.files.all { it.parent.isEmpty() })
                require(item.files.map { it.name.lowercase() }.toSet().size == item.files.size)
            } else {
                require(item.edition == TransferEdition.FILE && item.directory)
                validateFolder(folder, item.files)
            }
            require(
                item.files.all {
                    it.name == transferFileName(it.name) &&
                        (it.bytes == null || it.bytes in 0..MAX_FILE_BYTES)
                },
            )
            when (item.edition) {
                TransferEdition.FILE -> {
                    require(item.manga == null && item.chapter == null && item.directory == (folder != null))
                }
                else -> {
                    require(item.manga != null && item.manga in works.indices)
                    val chapter = requireNotNull(item.chapter)
                    require(chapter.url.length in 1..4096 && chapter.title.isNotBlank() && chapter.title.length <= 500)
                    require(chapter.number.isFinite())
                    if (item.directory) {
                        require(item.edition == TransferEdition.ORIGINAL)
                        require(item.files.any { it.name.substringAfterLast('.').lowercase() in imageTypes })
                        require(
                            item.files.all {
                                it.name == "ComicInfo.xml" ||
                                    it.name.substringAfterLast('.').lowercase() in imageTypes
                            },
                        )
                    } else {
                        val extension = item.files.single().name.substringAfterLast(".", "").lowercase()
                        require(extension in chapterTypes)
                        if (item.edition == TransferEdition.ENHANCED) require(extension == "cbz")
                    }
                }
            }
        }
        return this
    }
}

private fun validateFolder(folder: TransferFolder, files: List<TransferFile>) {
    require(folder.name == transferFileName(folder.name))
    require(folder.subfolders.size <= MAX_TRANSFER_FOLDERS)
    val directories = folder.subfolders.toHashSet()
    val paths = hashSetOf<List<String>>()
    for (path in folder.subfolders) {
        require(path.size in 1..MAX_TRANSFER_FOLDER_DEPTH && path.all { it == transferFileName(it) })
        require(path.size == 1 || path.dropLast(1) in directories)
        require(paths.add(path.map { it.lowercase(Locale.ROOT) }))
    }
    for (file in files) {
        require(file.parent.size <= MAX_TRANSFER_FOLDER_DEPTH)
        require(file.parent.isEmpty() || file.parent in directories)
        val path = file.parent + file.name
        require(paths.add(path.map { it.lowercase(Locale.ROOT) }))
    }
}

internal const val MAX_TRANSFER_FOLDERS = 10_000
internal const val MAX_TRANSFER_FOLDER_DEPTH = 32
internal const val MAX_TRANSFER_FILES = 100_000
internal const val MAX_TRANSFER_COVER_CHARS = 12_000
internal const val MAX_TRANSFER_COVERS_TOTAL_CHARS = 512_000
private const val MAX_FILE_BYTES = 1L shl 40
private const val MAX_OFFER_BYTES = 8 * 1024 * 1024
private const val CHUNK_BYTES = 128 * 1024
private val imageTypes = setOf("jpg", "jpeg", "png", "webp", "bmp", "gif", "avif", "heif", "heic")
private val chapterTypes = setOf("cbz", "zip", "cbr", "rar", "cb7", "7z", "cbt", "tar", "epub")
private val invalidFileCharacters = Regex("""[\\/:*?"<>|\p{Cc}\p{Cf}]""")

internal fun transferFileName(name: String): String {
    val clean = Normalizer.normalize(name, Normalizer.Form.NFC).replace(invalidFileCharacters, "_").trim().trimEnd('.')
    if (clean.isBlank()) return "file"
    if (clean.toByteArray().size <= 180) return clean
    val extension = clean.substringAfterLast('.', "").takeIf {
        it.length in 1..12 &&
            it.all { char -> char in '0'..'9' || char.lowercaseChar() in 'a'..'z' }
    }
    val base = if (extension == null) clean else clean.substringBeforeLast('.')
    val short = base.take(55).trimEnd { it == '.' || it == ' ' || it.isHighSurrogate() }.ifBlank { "file" }
    return if (extension == null) short else "$short.$extension"
}

/** A retry can only continue an unchanged, already approved offer. */
internal class TransferReceipt(val offer: TransferOffer) {
    var next = 0
        private set
    var bytes = 0L
        private set
    var kept = 0
        private set

    fun resume(other: TransferOffer): Int? = next.takeIf { other == offer }

    fun confirm(index: Int, transferred: Long, saved: Boolean) {
        check(index == next && index in offer.items.indices && transferred >= 0)
        bytes += transferred
        if (!saved) kept++
        next++
    }
}

internal class TransferPairing private constructor(private val code: String) {
    val certificatePin: String get() = code.take(PIN_LENGTH)
    val secret: String get() = code.substring(PIN_LENGTH)
    val displayCode: String get() = code.chunked(4).joinToString("-")

    fun matchesCertificate(certificate: ByteArray): Boolean = constantTimeEquals(
        certificatePin,
        certificatePin(certificate),
    )

    fun matchesSecret(candidate: String): Boolean = constantTimeEquals(secret, candidate)

    companion object {
        private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        private const val PIN_LENGTH = 12
        private const val SECRET_LENGTH = 8
        private val random = SecureRandom()

        fun create(certificate: ByteArray): TransferPairing {
            val secret = buildString { repeat(SECRET_LENGTH) { append(ALPHABET[random.nextInt(ALPHABET.length)]) } }
            return TransferPairing(certificatePin(certificate) + secret)
        }

        fun parse(text: String): TransferPairing? {
            val code = text.filterNot { it.isWhitespace() || it == '-' }.uppercase()
            return if (code.length == PIN_LENGTH + SECRET_LENGTH && code.all { it in ALPHABET }) {
                TransferPairing(code)
            } else {
                null
            }
        }

        fun isCertificatePin(value: String) = value.length == PIN_LENGTH && value.all { it in ALPHABET }

        fun certificatePin(certificate: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(certificate)
            return buildString {
                for (index in 0 until PIN_LENGTH) {
                    val bit = index * 5
                    val first = digest[bit / 8].toInt() and 255
                    val second = digest[bit / 8 + 1].toInt() and 255
                    val digit = ((first shl 8) or second) ushr (11 - bit % 8) and 31
                    append(ALPHABET[digit])
                }
            }
        }

        private fun constantTimeEquals(first: String, second: String): Boolean =
            MessageDigest.isEqual(first.toByteArray(Charsets.US_ASCII), second.toByteArray(Charsets.US_ASCII))
    }
}

/** Length-delimited messages over an already authenticated TLS connection. */
internal class TransferWire(input: InputStream, output: OutputStream) {
    private val incoming = DataInputStream(input)
    private val outgoing = DataOutputStream(output)
    private val block = ByteArray(CHUNK_BYTES)

    fun writeSecret(secret: String) {
        outgoing.writeUTF(secret)
        outgoing.flush()
    }

    fun readSecret(): String = incoming.readUTF()

    fun writeOffer(offer: TransferOffer) {
        val bytes = Json.encodeToString(offer.validate()).toByteArray()
        require(bytes.size in 1..MAX_OFFER_BYTES)
        outgoing.writeInt(bytes.size)
        outgoing.write(bytes)
        outgoing.flush()
    }

    fun readOffer(): TransferOffer {
        val size = incoming.readInt()
        if (size !in 1..MAX_OFFER_BYTES) throw IOException("Invalid transfer manifest length")
        val data = ByteArray(size)
        incoming.readFully(data)
        return Json.decodeFromString<TransferOffer>(data.decodeToString(throwOnInvalidSequence = true)).validate()
    }

    fun writeStatus(next: Int) {
        outgoing.writeInt(next)
        outgoing.flush()
    }

    fun readStatus(): Int = incoming.readInt()

    fun sendFile(file: TransferFile, input: InputStream, progress: (Int) -> Unit) {
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        while (true) {
            val count = input.read(block)
            if (count < 0) break
            if (count == 0) throw IOException("Empty read from the source")
            size += count
            checkSize(file, size)
            outgoing.writeInt(count)
            outgoing.write(block, 0, count)
            digest.update(block, 0, count)
            progress(count)
        }
        if (file.bytes != null && file.bytes != size) throw IOException("Source size changed")
        outgoing.writeInt(0)
        outgoing.write(digest.digest())
        outgoing.flush()
    }

    fun receiveFile(file: TransferFile, output: OutputStream, progress: (Int) -> Unit) {
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        while (true) {
            val count = incoming.readInt()
            if (count == 0) break
            if (count !in 1..block.size) throw IOException("Invalid transfer block")
            size += count
            checkSize(file, size)
            incoming.readFully(block, 0, count)
            output.write(block, 0, count)
            digest.update(block, 0, count)
            progress(count)
        }
        if (file.bytes != null && file.bytes != size) throw IOException("Received size differs from the manifest")
        val expected = ByteArray(32)
        incoming.readFully(expected)
        if (!MessageDigest.isEqual(expected, digest.digest())) throw IOException("Transfer checksum mismatch")
    }

    private fun checkSize(file: TransferFile, size: Long) {
        if (size > (file.bytes ?: MAX_FILE_BYTES)) throw IOException("File exceeds the permitted transfer length")
    }
}
