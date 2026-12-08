package eu.kanade.tachiyomi.data.transfer

import android.net.LinkAddress
import android.net.Network
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.Socket
import java.net.SocketException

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

    @Test
    fun `uses the system route with the selected local address when explicit binding is denied`() {
        val selectedAddress = ip("127.0.0.1")
        val network = mockk<Network> {
            every { bindSocket(any<Socket>()) } throws SocketException("Operation not permitted")
        }
        val link = WifiLink(
            network = network,
            local = mockk<LinkAddress> { every { address } returns selectedAddress },
        )

        link.createTransferSocket().use {
            assertTrue(it.isBound)
            assertEquals(selectedAddress, it.localAddress)
        }
    }

    private fun ip(host: String): InetAddress = InetAddress.getByName(host)
}
