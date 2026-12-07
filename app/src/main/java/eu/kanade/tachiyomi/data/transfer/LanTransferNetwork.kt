package eu.kanade.tachiyomi.data.transfer

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.Network
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okio.buffer
import okio.sink
import okio.source
import java.io.Closeable
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Date
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager
import javax.security.auth.x500.X500Principal
import kotlin.coroutines.resume

private const val SERVICE_TYPE = "_grimorio-share._tcp."
private const val RECEIVE_KEY = "grimorio.lan.transfer"
private val modernTls = setOf("TLSv1.2", "TLSv1.3")

internal class WifiTransferNetwork(context: Context) {
    private val connectivity = requireNotNull(context.getSystemService(ConnectivityManager::class.java))
    private val nsd = requireNotNull(context.getSystemService(NsdManager::class.java))

    @Suppress("DEPRECATION")
    fun wifi(): WifiLink? {
        for (network in listOfNotNull(connectivity.activeNetwork) + connectivity.allNetworks) {
            val caps = connectivity.getNetworkCapabilities(network) ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            ) {
                continue
            }
            val address = connectivity.getLinkProperties(network)?.linkAddresses
                ?.firstOrNull { it.address is Inet4Address && !it.address.isLoopbackAddress }
            if (address != null) return WifiLink(network, address)
        }
        return null
    }

    fun advertise(port: Int, failed: () -> Unit): Closeable {
        val listener = object : NsdManager.RegistrationListener {
            override fun onRegistrationFailed(service: NsdServiceInfo, errorCode: Int) = failed()
            override fun onUnregistrationFailed(service: NsdServiceInfo, errorCode: Int) = Unit
            override fun onServiceRegistered(service: NsdServiceInfo) = Unit
            override fun onServiceUnregistered(service: NsdServiceInfo) = Unit
        }
        val service = NsdServiceInfo().apply {
            serviceName = "Grimório IA · ${Build.MODEL.take(36)}"
            serviceType = SERVICE_TYPE
            setPort(port)
        }
        nsd.registerService(service, NsdManager.PROTOCOL_DNS_SD, listener)
        return Closeable { runCatching { nsd.unregisterService(listener) } }
    }

    fun discover(changed: (List<NsdServiceInfo>) -> Unit, failed: () -> Unit): Closeable {
        val services = linkedMapOf<String, NsdServiceInfo>()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(type: String, errorCode: Int) = failed()
            override fun onStopDiscoveryFailed(type: String, errorCode: Int) = Unit
            override fun onDiscoveryStarted(type: String) = Unit
            override fun onDiscoveryStopped(type: String) = Unit

            override fun onServiceFound(service: NsdServiceInfo) = synchronized(services) {
                services[service.serviceName] = service
                changed(services.values.toList())
            }

            override fun onServiceLost(service: NsdServiceInfo) = synchronized(services) {
                services.remove(service.serviceName)
                changed(services.values.toList())
            }
        }
        nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        return Closeable { runCatching { nsd.stopServiceDiscovery(listener) } }
    }

    @Suppress("DEPRECATION")
    suspend fun resolve(service: NsdServiceInfo, wifi: WifiLink): InetSocketAddress? = withTimeoutOrNull(8_000) {
        suspendCancellableCoroutine { result ->
            val listener = object : NsdManager.ResolveListener {
                override fun onResolveFailed(service: NsdServiceInfo, errorCode: Int) {
                    if (result.isActive) result.resume(null)
                }

                override fun onServiceResolved(service: NsdServiceInfo) {
                    if (!result.isActive) return
                    val addresses = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        service.hostAddresses
                    } else {
                        listOfNotNull(service.host)
                    }
                    val ip = addresses.firstOrNull(wifi::contains)
                    result.resume(ip?.let { InetSocketAddress(it, service.port) })
                }
            }
            nsd.resolveService(service, listener)
        }
    }
}

internal class WifiLink(val network: Network, private val local: LinkAddress) {
    val address: InetAddress get() = local.address

    fun contains(address: InetAddress): Boolean {
        if (address !is Inet4Address || address.isAnyLocalAddress || address.isLoopbackAddress ||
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
                enabledProtocols = supportedProtocols.filter { it in modernTls }.toTypedArray()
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
                            .setDigests(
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
            val keyManager = TransferKeyManager(privateKey, certificate)
            val tls = SSLContext.getInstance("TLS").apply { init(arrayOf<KeyManager>(keyManager), null, null) }
            return TransferTlsReceiver(tls, TransferPairing.create(certificate.encoded))
        }
    }
}

private class TransferKeyManager(
    private val key: PrivateKey,
    private val cert: X509Certificate,
) : X509ExtendedKeyManager() {
    override fun getPrivateKey(alias: String?) = key.takeIf { alias == RECEIVE_KEY }
    override fun getCertificateChain(alias: String?) = if (alias == RECEIVE_KEY) arrayOf(cert) else null
    override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = null
    override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = null
    override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?) =
        if (keyType == key.algorithm) arrayOf(RECEIVE_KEY) else null
    override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?) =
        getServerAliases(keyType, issuers)?.first()
}

internal fun transferClientTls(socket: Socket, peer: InetSocketAddress, pairing: TransferPairing): SSLSocket {
    val trust = object : X509TrustManager {
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            throw CertificateException("Client certificate is not used")
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            val certificate = chain?.singleOrNull() ?: throw CertificateException("Missing paired certificate")
            certificate.checkValidity()
            if (!pairing.matchesCertificate(certificate.encoded)) throw CertificateException("Wrong pairing code")
        }
    }
    val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf<TrustManager>(trust), null) }
    return (tls.socketFactory.createSocket(socket, peer.hostString, peer.port, true) as SSLSocket).apply {
        enabledProtocols = supportedProtocols.filter { it in modernTls }.toTypedArray()
    }
}

internal fun SSLSocket.transferWire(): TransferWire {
    soTimeout = 8_000
    try {
        startHandshake()
    } catch (error: IOException) {
        close()
        throw error
    }
    soTimeout = 180_000
    return TransferWire(
        getInputStream().source().buffer().inputStream(),
        getOutputStream().sink().buffer().outputStream(),
    )
}
