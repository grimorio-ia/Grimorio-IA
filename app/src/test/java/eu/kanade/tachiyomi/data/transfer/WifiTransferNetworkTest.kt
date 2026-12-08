package eu.kanade.tachiyomi.data.transfer

import android.net.LinkAddress
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.net.InetAddress

class WifiTransferNetworkTest {
    private val wifi = WifiLink(
        network = mockk(),
        local = mockk<LinkAddress> {
            every { address } returns ip("192.168.1.30")
            every { prefixLength } returns 24
        },
    )

    @Test
    fun `prefers the listener address and retains other local addresses from discovery`() {
        val other = ip("192.168.1.40")
        val listener = ip("192.168.1.41")
        val addresses = listOf(ip("::1"), ip("192.168.2.40"), other, listener, wifi.address)
        val endpoints = wifi.peerEndpoints("192.168.1.41", addresses, 8080)

        assertEquals(listOf(listener, other), endpoints.map { it.address })
        assertEquals(listOf(8080, 8080), endpoints.map { it.port })
    }

    @Test
    fun `ignores a nonlocal listener address and supports receivers that only publish DNS records`() {
        val discovered = ip("192.168.1.40")
        for (listener in listOf(null, "192.168.2.41", "invalid")) {
            assertEquals(discovered, wifi.peerEndpoints(listener, listOf(discovered), 8080).single().address)
        }
    }

    private fun ip(host: String): InetAddress = InetAddress.getByName(host)
}
