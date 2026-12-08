package eu.kanade.tachiyomi.data.transfer

import okio.buffer
import okio.sink
import okio.source
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

internal val transferTlsProtocols = setOf("TLSv1.2", "TLSv1.3")
private const val TLS_ALIAS = "grimorio.transfer"

internal fun transferServerTls(key: PrivateKey, certificate: X509Certificate): SSLContext {
    val manager = TransferKeyManager(key, certificate)
    return SSLContext.getInstance("TLS").apply { init(arrayOf<KeyManager>(manager), null, null) }
}

private class TransferKeyManager(
    private val key: PrivateKey,
    private val cert: X509Certificate,
) : X509ExtendedKeyManager() {
    override fun getPrivateKey(alias: String?) = key.takeIf { alias == TLS_ALIAS }
    override fun getCertificateChain(alias: String?) = if (alias == TLS_ALIAS) arrayOf(cert) else null
    override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = null
    override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = null
    override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? {
        // Some Android TLS providers request the signing algorithm alongside the EC key type.
        val ecSigned = key.algorithm == "EC" && keyType == "EC_EC" && cert.sigAlgName.contains("ECDSA", true)
        return if (keyType == key.algorithm || ecSigned) arrayOf(TLS_ALIAS) else null
    }
    override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?) =
        getServerAliases(keyType, issuers)?.first()
}

internal fun transferClientTls(socket: Socket, peer: InetSocketAddress, pairing: TransferPairing): SSLSocket =
    transferClientTls(socket, peer, pairing.certificatePin)

internal fun transferClientTls(socket: Socket, peer: InetSocketAddress, certificatePin: String): SSLSocket {
    require(TransferPairing.isCertificatePin(certificatePin))
    val trust = object : X509TrustManager {
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            throw CertificateException("Client certificate is not used")
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            val certificate = chain?.singleOrNull() ?: throw CertificateException("Missing paired certificate")
            certificate.checkValidity()
            if (TransferPairing.certificatePin(certificate.encoded) != certificatePin) {
                throw CertificateException("Wrong transfer certificate")
            }
        }
    }
    val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf<TrustManager>(trust), null) }
    return (tls.socketFactory.createSocket(socket, peer.hostString, peer.port, true) as SSLSocket).apply {
        enabledProtocols = supportedProtocols.filter { it in transferTlsProtocols }.toTypedArray()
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
