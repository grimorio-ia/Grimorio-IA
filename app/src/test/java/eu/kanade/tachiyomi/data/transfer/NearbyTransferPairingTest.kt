package eu.kanade.tachiyomi.data.transfer

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class NearbyTransferPairingTest {
    private val sender = "0123456789abcdef0123456789abcdef"
    private val receiver = "fedcba9876543210fedcba9876543210"
    private val certificate = TransferPairing.certificatePin(byteArrayOf(1, 2, 3))

    @Test
    fun `the request commits the sender without including its nonce`() {
        val request = NearbyTransferPairing.request(sender)
        val commitment = checkNotNull(NearbyTransferPairing.readCommitment(request))
        assertFalse(request.contains(sender))
        assertTrue(NearbyTransferPairing.verify(commitment, sender))
        assertFalse(NearbyTransferPairing.verify(commitment, receiver))
        assertFalse(NearbyTransferPairing.verify(commitment, "invalid"))
        assertNull(NearbyTransferPairing.readCommitment("nearby-v2:" + sender))
        assertNull(NearbyTransferPairing.readCommitment("ABCD2345"))
    }

    @Test
    fun `comparison binds both nonces and the receiving certificate`() {
        val code = NearbyTransferPairing.comparison(sender, receiver, certificate)
        assertTrue(code.matches(Regex("[0-9]{6}")))
        assertEquals(code, NearbyTransferPairing.comparison(sender, receiver, certificate))
        assertNotEquals(code, NearbyTransferPairing.comparison(receiver, sender, certificate))
        assertNotEquals(
            code,
            NearbyTransferPairing.comparison(sender, receiver, TransferPairing.certificatePin(byteArrayOf(4, 5, 6))),
        )
    }
}
