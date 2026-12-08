package eu.kanade.tachiyomi.data.transfer

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom

internal object NearbyTransferPairing {
    private const val PREFIX = "nearby-v2:"
    private val random = SecureRandom()
    private val noncePattern = Regex("[0-9a-f]{32}")
    private val commitmentPattern = Regex("[0-9a-f]{64}")

    fun nonce(): String = ByteArray(16).also(random::nextBytes).toHexString()

    fun request(nonce: String): String = PREFIX + commit(nonce)

    fun readCommitment(request: String): String? =
        request.takeIf { it.startsWith(PREFIX) }?.removePrefix(PREFIX)?.takeIf(commitmentPattern::matches)

    fun validNonce(nonce: String): Boolean = noncePattern.matches(nonce)

    fun verify(commitment: String, nonce: String): Boolean =
        validNonce(nonce) && MessageDigest.isEqual(commitment.toByteArray(), commit(nonce).toByteArray())

    // Each peer must fix its contribution before seeing the other's nonce.
    fun comparison(senderNonce: String, receiverNonce: String, pin: String): String {
        require(validNonce(senderNonce) && validNonce(receiverNonce) && TransferPairing.isCertificatePin(pin))
        val digest = sha256("grimorio-transfer-v2:$senderNonce:$receiverNonce:$pin")
        return (ByteBuffer.wrap(digest).int.toUInt() % 1_000_000u).toString().padStart(6, '0')
    }

    private fun commit(nonce: String): String {
        require(validNonce(nonce))
        return sha256(nonce).toHexString()
    }

    private fun sha256(value: String): ByteArray = MessageDigest.getInstance(
        "SHA-256",
    ).digest(value.encodeToByteArray())
}
