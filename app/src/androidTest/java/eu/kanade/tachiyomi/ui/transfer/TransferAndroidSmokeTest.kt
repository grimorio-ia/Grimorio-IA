package eu.kanade.tachiyomi.ui.transfer

import android.content.ClipData
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.data.transfer.NearbyTransferPairing
import eu.kanade.tachiyomi.data.transfer.TransferTlsReceiver
import eu.kanade.tachiyomi.data.transfer.WifiTransferNetwork
import eu.kanade.tachiyomi.data.transfer.decodeTransferThumbnail
import eu.kanade.tachiyomi.data.transfer.transferClientTls
import eu.kanade.tachiyomi.data.transfer.transferWire
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket

@RunWith(AndroidJUnit4::class)
class TransferAndroidSmokeTest {

    @Test
    fun frameworkTlsPairsUsingTheAndroidKeystore() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val wifi = checkNotNull(WifiTransferNetwork(context).wifi())
        val receiver = TransferTlsReceiver.create()
        val pin = receiver.pairing.certificatePin
        val executor = Executors.newSingleThreadExecutor()
        try {
            receiver.listen(wifi).use { server ->
                server.soTimeout = 8_000
                val accepted = executor.submit<String> {
                    (server.accept() as SSLSocket).use { socket ->
                        val wire = socket.transferWire()
                        val commitment = checkNotNull(NearbyTransferPairing.readCommitment(wire.readSecret()))
                        val nonce = NearbyTransferPairing.nonce()
                        wire.writeSecret(nonce)
                        val senderNonce = wire.readSecret()
                        assertTrue(NearbyTransferPairing.verify(commitment, senderNonce))
                        NearbyTransferPairing.comparison(senderNonce, nonce, pin)
                    }
                }
                val address = InetSocketAddress(wifi.address, server.localPort)
                val comparison = Socket().use { raw ->
                    raw.connect(address, 8_000)
                    transferClientTls(raw, address, pin).use { socket ->
                        val wire = socket.transferWire()
                        val nonce = NearbyTransferPairing.nonce()
                        wire.writeSecret(NearbyTransferPairing.request(nonce))
                        val receiverNonce = wire.readSecret()
                        wire.writeSecret(nonce)
                        NearbyTransferPairing.comparison(nonce, receiverNonce, pin)
                    }
                }
                assertEquals(comparison, accepted.get(10, TimeUnit.SECONDS))
            }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun onlyBoundedJpegThumbnailsAreDecoded() {
        val image = Bitmap.createBitmap(72, 108, Bitmap.Config.ARGB_8888)
        val jpeg = try {
            image.eraseColor(Color.RED)
            ByteArrayOutputStream().use { output ->
                check(image.compress(Bitmap.CompressFormat.JPEG, 75, output))
                Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)
            }
        } finally {
            image.recycle()
        }
        val decoded = checkNotNull(decodeTransferThumbnail(jpeg))
        try {
            assertEquals(72, decoded.width)
            assertEquals(108, decoded.height)
        } finally {
            decoded.recycle()
        }
        assertNull(decodeTransferThumbnail("invalid!"))
        assertNull(decodeTransferThumbnail("A".repeat(12_001)))
    }

    @Test
    fun shareReadsSingleMultipleAndClipDataWithoutDuplicates() {
        val first = Uri.parse("content://photos/first")
        val second = Uri.parse("content://photos/second")
        val single = Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, first)
        assertEquals(listOf(first), single.sharedTransferUris())
        val multiple = Intent(Intent.ACTION_SEND_MULTIPLE)
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(first, second))
        multiple.clipData = ClipData.newRawUri("Photo", first)
        assertEquals(listOf(first, second), multiple.sharedTransferUris())
        val clipOnly = Intent(Intent.ACTION_SEND).apply { clipData = ClipData.newRawUri("Photo", second) }
        assertEquals(listOf(second), clipOnly.sharedTransferUris())
        assertTrue(Intent(Intent.ACTION_VIEW).putExtra(Intent.EXTRA_STREAM, first).sharedTransferUris().isEmpty())
    }
}
