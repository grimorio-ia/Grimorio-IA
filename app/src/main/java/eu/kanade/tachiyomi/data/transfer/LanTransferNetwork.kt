package eu.kanade.tachiyomi.data.transfer

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.Network
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.ext.SdkExtensions
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import logcat.LogPriority
import logcat.logcat
import java.io.Closeable
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.Date
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.security.auth.x500.X500Principal
import kotlin.coroutines.resume

private const val SERVICE_TYPE = "_grimorio-share._tcp."
private const val RECEIVE_KEY = "grimorio.lan.transfer.v2"
private const val CERTIFICATE_ATTRIBUTE = "pair-v2"
private const val LISTENER_IPV4_ATTRIBUTE = "ipv4"
private const val COVERS_ATTRIBUTE = "covers"
private const val FOLDERS_ATTRIBUTE = "folders"
internal val wifiTransferDeviceName: String get() = Build.MODEL.ifBlank { "Grimório IA" }.take(18)

internal data class ResolvedTransferPeer(
    val wifi: WifiLink,
    val endpoints: List<InetSocketAddress>,
    val certificatePin: String?,
    val supportsCoverThumbnails: Boolean,
    val supportsFolders: Boolean,
)

internal class WifiTransferNetwork(private val context: Context) {
    private val connectivity = requireNotNull(context.getSystemService(ConnectivityManager::class.java))
    private val nsd = requireNotNull(context.getSystemService(NsdManager::class.java))
    private val wifiManager = context.getSystemService(WifiManager::class.java)

    @Suppress("DEPRECATION")
    fun wifi(): WifiLink? {
        return (listOfNotNull(connectivity.activeNetwork) + connectivity.allNetworks).distinct()
            .firstNotNullOfOrNull(::wifiLink)
    }

    private fun wifiLink(network: Network): WifiLink? {
        val caps = connectivity.getNetworkCapabilities(network) ?: return null
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        ) {
            return null
        }
        val address = connectivity.getLinkProperties(network)?.linkAddresses
            ?.firstOrNull { it.address is Inet4Address && !it.address.isLoopbackAddress }
        return address?.let { WifiLink(network, it) }
    }

    private fun hasNsdExtension(version: Int): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            SdkExtensions.getExtensionVersion(Build.VERSION_CODES.TIRAMISU) >= version

    fun advertise(
        wifi: WifiLink,
        port: Int,
        certificatePin: String,
        registered: (String) -> Unit,
        failed: () -> Unit,
    ): Closeable {
        val listener = object : NsdManager.RegistrationListener {
            override fun onRegistrationFailed(service: NsdServiceInfo, errorCode: Int) = failed()
            override fun onUnregistrationFailed(service: NsdServiceInfo, errorCode: Int) = Unit
            override fun onServiceRegistered(service: NsdServiceInfo) = registered(service.serviceName)
            override fun onServiceUnregistered(service: NsdServiceInfo) = Unit
        }
        val service = NsdServiceInfo().apply {
            serviceName = wifiTransferDeviceName
            serviceType = SERVICE_TYPE
            setPort(port)
            if (hasNsdExtension(3)) network = wifi.network
            setAttribute(CERTIFICATE_ATTRIBUTE, certificatePin)
            setAttribute(LISTENER_IPV4_ATTRIBUTE, wifi.address.hostAddress)
            setAttribute(COVERS_ATTRIBUTE, "1")
            setAttribute(FOLDERS_ATTRIBUTE, "1")
        }
        return keepMulticast("receive") {
            nsd.registerService(service, NsdManager.PROTOCOL_DNS_SD, listener)
            Closeable { runCatching { nsd.unregisterService(listener) } }
        }
    }

    fun discover(changed: (List<NsdServiceInfo>) -> Unit, failed: () -> Unit): Closeable {
        val services = linkedMapOf<String, NsdServiceInfo>()
        val closed = AtomicBoolean(false)
        val listener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(type: String, errorCode: Int) {
                if (!closed.get()) failed()
            }
            override fun onStopDiscoveryFailed(type: String, errorCode: Int) = Unit
            override fun onDiscoveryStarted(type: String) = Unit
            override fun onDiscoveryStopped(type: String) = Unit

            override fun onServiceFound(service: NsdServiceInfo) = synchronized(services) {
                if (closed.get()) return@synchronized
                services[service.serviceName] = service
                changed(services.values.toList())
            }

            override fun onServiceLost(service: NsdServiceInfo) = synchronized(services) {
                if (closed.get()) return@synchronized
                services.remove(service.serviceName)
                changed(services.values.toList())
            }
        }
        return keepMulticast("discover") {
            val currentWifi = wifi()
            if (currentWifi != null && hasNsdExtension(3)) {
                nsd.discoverServices(
                    SERVICE_TYPE,
                    NsdManager.PROTOCOL_DNS_SD,
                    currentWifi.network,
                    context.mainExecutor,
                    listener,
                )
            } else {
                nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            }
            Closeable {
                synchronized(services) { closed.set(true) }
                runCatching { nsd.stopServiceDiscovery(listener) }
            }
        }
    }

    private fun keepMulticast(name: String, start: () -> Closeable): Closeable {
        val lock = wifiManager?.createMulticastLock("grimorio-transfer-$name")
        lock?.acquire()
        return try {
            val session = start()
            Closeable {
                try {
                    session.close()
                } finally {
                    if (lock?.isHeld == true) lock.release()
                }
            }
        } catch (error: Exception) {
            if (lock?.isHeld == true) lock.release()
            throw error
        }
    }

    @Suppress("DEPRECATION")
    suspend fun resolve(service: NsdServiceInfo, wifi: WifiLink): ResolvedTransferPeer? = withTimeoutOrNull(8_000) {
        suspendCancellableCoroutine { result ->
            val listener = object : NsdManager.ResolveListener {
                override fun onResolveFailed(service: NsdServiceInfo, errorCode: Int) {
                    if (result.isActive) result.resume(null)
                }

                override fun onServiceResolved(service: NsdServiceInfo) {
                    if (!result.isActive) return
                    val advertisedNetwork = if (hasNsdExtension(3)) service.network else null
                    val local = if (advertisedNetwork == null) wifi else wifiLink(advertisedNetwork)
                    val addresses = if (hasNsdExtension(7)) service.hostAddresses else listOfNotNull(service.host)
                    val listenerIpv4 = service.attributes[LISTENER_IPV4_ATTRIBUTE]?.decodeToString()
                    val endpoints = local?.peerEndpoints(listenerIpv4, addresses, service.port).orEmpty()
                    val pin = service.attributes[CERTIFICATE_ATTRIBUTE]?.decodeToString()
                        ?.takeIf(TransferPairing::isCertificatePin)
                    val peer = if (local != null && endpoints.isNotEmpty()) {
                        val supportsCovers = service.attributes[COVERS_ATTRIBUTE]?.decodeToString() == "1"
                        val supportsFolders = service.attributes[FOLDERS_ATTRIBUTE]?.decodeToString() == "1"
                        ResolvedTransferPeer(local, endpoints, pin, supportsCovers, supportsFolders)
                    } else {
                        null
                    }
                    result.resume(peer)
                }
            }
            nsd.resolveService(service, listener)
        }
    }
}

internal class WifiLink(val network: Network, private val local: LinkAddress) {
    val address: InetAddress get() = local.address

    fun createTransferSocket(): Socket {
        val socket = Socket()
        try {
            network.bindSocket(socket)
            return socket
        } catch (error: Exception) {
            socket.close()
            if (error !is IOException && error !is SecurityException) throw error
        }

        // Use Android's routing policy when it refuses explicit Wi-Fi selection.
        logcat(priority = LogPriority.INFO) {
            "Wi-Fi transfer using Android routing after explicit network binding failed"
        }
        return Socket().apply {
            try {
                bind(InetSocketAddress(address, 0))
            } catch (error: Exception) {
                close()
                throw error
            }
        }
    }

    fun peerEndpoints(listenerIpv4: String?, addresses: List<InetAddress>, port: Int): List<InetSocketAddress> {
        if (port !in 1..65535) return emptyList()
        // The TLS server listens on one IPv4 address. DNS-SD may return other host addresses first.
        val listener = listenerIpv4?.let { manualEndpoint("$it:$port") }
        return (listOfNotNull(listener) + addresses.filter(::contains).map { InetSocketAddress(it, port) })
            .distinct()
            .take(3)
    }

    fun contains(address: InetAddress): Boolean {
        if (address !is Inet4Address ||
            address.isAnyLocalAddress ||
            address.isLoopbackAddress ||
            address.isMulticastAddress ||
            address == local.address
        ) {
            return false
        }
        val first = local.address.address
        val second = address.address
        for (i in first.indices) {
            val bits = (local.prefixLength - i * 8).coerceIn(0, 8)
            val mask = (255 shl (8 - bits)) and 255
            if ((first[i].toInt() xor second[i].toInt()) and mask != 0) return false
        }
        return true
    }

    fun manualEndpoint(value: String): InetSocketAddress? {
        val pieces = value.trim().split(':')
        val port = pieces.getOrNull(1)?.toIntOrNull() ?: return null
        val octets = pieces.first().split('.').map { it.toIntOrNull() ?: return null }
        if (pieces.size != 2 || octets.size != 4 || octets.any { it !in 0..255 } || port !in 1..65535) return null
        val ip = InetAddress.getByAddress(octets.map(Int::toByte).toByteArray())
        return if (contains(ip)) InetSocketAddress(ip, port) else null
    }
}

internal class TransferTlsReceiver private constructor(private val context: SSLContext, val pairing: TransferPairing) {
    fun listen(wifi: WifiLink): SSLServerSocket =
        (context.serverSocketFactory.createServerSocket() as SSLServerSocket).apply {
            try {
                enabledProtocols = supportedProtocols.filter { it in transferTlsProtocols }.toTypedArray()
                bind(InetSocketAddress(wifi.address, 0), 4)
            } catch (error: Exception) {
                close()
                throw error
            }
        }

    companion object {
        @Synchronized
        fun create(): TransferTlsReceiver {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val now = System.currentTimeMillis()
            val existing = store.getCertificate(RECEIVE_KEY) as? X509Certificate
            if (existing == null || existing.notAfter.time <= now) {
                KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
                    initialize(
                        KeyGenParameterSpec.Builder(RECEIVE_KEY, KeyProperties.PURPOSE_SIGN)
                            // Conscrypt passes an already hashed ECDSA signature input to Android Keystore.
                            .setDigests(
                                KeyProperties.DIGEST_NONE,
                                KeyProperties.DIGEST_SHA256,
                                KeyProperties.DIGEST_SHA384,
                                KeyProperties.DIGEST_SHA512,
                            )
                            .setCertificateSubject(X500Principal("CN=Grimorio IA"))
                            .setCertificateNotBefore(Date(now - 86_400_000L))
                            .setCertificateNotAfter(Date(now + 315_360_000_000L))
                            .build(),
                    )
                    generateKeyPair()
                }
            }
            val certificate = store.getCertificate(RECEIVE_KEY) as X509Certificate
            val privateKey = store.getKey(RECEIVE_KEY, null) as PrivateKey
            val tls = transferServerTls(privateKey, certificate)
            return TransferTlsReceiver(tls, TransferPairing.create(certificate.encoded))
        }
    }
}
