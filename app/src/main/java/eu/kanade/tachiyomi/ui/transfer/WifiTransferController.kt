package eu.kanade.tachiyomi.ui.transfer

import android.content.Context
import android.net.Uri
import android.net.nsd.NsdServiceInfo
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.download.QueuedChapterFile
import eu.kanade.tachiyomi.data.transfer.LanTransferStorage
import eu.kanade.tachiyomi.data.transfer.MangaTransferEdition
import eu.kanade.tachiyomi.data.transfer.NearbyTransferPairing
import eu.kanade.tachiyomi.data.transfer.OutgoingTransfer
import eu.kanade.tachiyomi.data.transfer.TransferOffer
import eu.kanade.tachiyomi.data.transfer.TransferPairing
import eu.kanade.tachiyomi.data.transfer.TransferReceipt
import eu.kanade.tachiyomi.data.transfer.TransferTlsReceiver
import eu.kanade.tachiyomi.data.transfer.TransferWire
import eu.kanade.tachiyomi.data.transfer.WifiLink
import eu.kanade.tachiyomi.data.transfer.WifiTransferNetwork
import eu.kanade.tachiyomi.data.transfer.transferClientTls
import eu.kanade.tachiyomi.data.transfer.transferWire
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import logcat.LogPriority
import mihon.app.di.appGraph
import mihon.core.metro.AppCoroutineScope
import tachiyomi.core.common.util.system.logcat
import java.io.Closeable
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket

internal enum class TransferPhase {
    IDLE,
    PREPARING,
    CONNECTING,
    LISTENING,
    PAIRING,
    WAITING_APPROVAL,
    REVIEW,
    TRANSFERRING,
    PAUSED,
    COMPLETE,
    ERROR,
    ;

    val active: Boolean get() = this != IDLE && this != COMPLETE && this != ERROR
}

internal enum class TransferDirection { SEND, RECEIVE }

internal enum class TransferIssue {
    NO_FILES,
    WIFI,
    ADDRESS,
    PEER_RESOLUTION,
    PEER_UNREACHABLE,
    SOURCE_UNAVAILABLE,
    SOURCE_FOLDER_UNAVAILABLE,
    FOLDER_UNSUPPORTED,
    SERVICE_BLOCKED,
    AUTHENTICATION,
    PEER_PAUSED,
    DELETE_FAILED,
    CODE,
    MANUAL_REQUIRED,
    DECLINED,
    TIMED_OUT,
    INTERRUPTED,
    FAILED,
}

internal data class WifiTransferState(
    val phase: TransferPhase = TransferPhase.IDLE,
    val issue: TransferIssue? = null,
    val session: Long = 0,
    val direction: TransferDirection? = null,
    val peers: List<NsdServiceInfo> = emptyList(),
    val discoveryFailed: Boolean = false,
    val outgoing: OutgoingTransfer? = null,
    val incoming: TransferOffer? = null,
    val address: String? = null,
    val code: String? = null,
    val comparison: String? = null,
    val peerName: String? = null,
    val localName: String? = null,
    val completed: Int = 0,
    val bytes: Long = 0,
    val bytesPerSecond: Double = 0.0,
    val kept: Int = 0,
    val saved: Int = 0,
    val canRetry: Boolean = false,
)

@Inject
@SingleIn(AppScope::class)
class WifiTransferController(
    private val context: Context,
    @AppCoroutineScope private val scope: CoroutineScope,
) {
    private val storage = LanTransferStorage(context)
    private val network = WifiTransferNetwork(context)
    private val mutableState = MutableStateFlow(WifiTransferState())
    internal val state = mutableState.asStateFlow()

    private var discovery: Closeable? = null
    private var nextSession = 0L

    @Volatile private var running: TransferOperation? = null

    @Volatile private var approval: CompletableDeferred<ReceiveDecision>? = null

    @Volatile private var senderConfirmation: CompletableDeferred<Boolean>? = null

    @Volatile private var receiving: TransferOperation? = null

    @Volatile private var lastDestination: TransferDestination? = null

    internal fun discover() {
        if (discovery != null) return
        mutableState.update { it.copy(discoveryFailed = false) }
        val failed = { mutableState.update { it.copy(discoveryFailed = true) } }
        discovery = runCatching {
            network.discover({ peers -> mutableState.update { it.copy(peers = peers) } }, failed)
        }.onFailure { failed() }.getOrNull()
    }

    internal fun stopDiscovery() {
        discovery?.close()
        discovery = null
        mutableState.update { it.copy(peers = emptyList()) }
    }

    internal fun prepareFiles(uris: List<Uri>) = prepare {
        try {
            storage.files(uris)
        } catch (error: SecurityException) {
            throw TransferFailure(TransferIssue.SOURCE_UNAVAILABLE, error)
        } catch (error: IOException) {
            throw TransferFailure(TransferIssue.SOURCE_UNAVAILABLE, error)
        }
    }

    internal fun prepareFolder(tree: Uri) = prepare {
        try {
            storage.folder(tree).also { it.offer.validate() }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            throw TransferFailure(TransferIssue.SOURCE_FOLDER_UNAVAILABLE, error)
        }
    }

    internal fun prepareManga(ids: Set<Long>, edition: MangaTransferEdition) = prepare { storage.library(ids, edition) }

    private fun prepare(buildOffer: suspend () -> OutgoingTransfer) {
        launch(TransferPhase.PREPARING) { operation ->
            lastDestination = null
            update(operation) { it.copy(outgoing = null, completed = 0, bytes = 0, canRetry = false) }
            val plan = buildOffer()
            if (plan.offer.items.isNotEmpty()) plan.offer.validate()
            update(operation) {
                it.copy(
                    phase = TransferPhase.IDLE,
                    outgoing = plan,
                    issue = TransferIssue.NO_FILES.takeIf { plan.offer.items.isEmpty() },
                )
            }
        }
    }

    internal fun send(service: NsdServiceInfo?, address: String = "", code: String = "") {
        val plan = state.value.outgoing?.takeIf { it.offer.items.isNotEmpty() } ?: return
        val pairing = code.takeIf(String::isNotBlank)?.let(TransferPairing::parse)
        if ((code.isNotBlank() && pairing == null) || (service == null && pairing == null)) {
            mutableState.update { it.copy(issue = TransferIssue.CODE) }
            return
        }
        if (running != null) return
        val destination = TransferDestination(service, address, code, plan.offer.id)
        val retry = state.value.canRetry && lastDestination == destination
        lastDestination = destination
        launch(TransferPhase.CONNECTING, TransferDirection.SEND, preserveProgress = retry) { operation ->
            val wifi = network.wifi() ?: throw TransferFailure(TransferIssue.WIFI)
            update(operation) { it.copy(peerName = service?.serviceName, canRetry = true) }
            val resolved = service?.let {
                try {
                    network.resolve(it, wifi)
                } catch (error: SecurityException) {
                    throw TransferFailure(TransferIssue.PEER_RESOLUTION, error)
                } catch (error: IllegalArgumentException) {
                    throw TransferFailure(TransferIssue.PEER_RESOLUTION, error)
                }
            }
            if (resolved?.supportsFolders == false && plan.offer.items.any { it.folder != null }) {
                throw TransferFailure(TransferIssue.FOLDER_UNSUPPORTED)
            }
            val endpoints = if (service == null) {
                listOf(wifi.manualEndpoint(address) ?: throw TransferFailure(TransferIssue.ADDRESS))
            } else {
                resolved?.endpoints ?: throw TransferFailure(TransferIssue.PEER_RESOLUTION)
            }
            val pin = pairing?.certificatePin ?: resolved?.certificatePin
                ?: throw TransferFailure(TransferIssue.MANUAL_REQUIRED)
            operation.withPeerConnection(resolved?.wifi ?: wifi, endpoints) { raw, peer ->
                try {
                    transferClientTls(raw, peer, pin).use { socket ->
                        val wire = socket.transferWire()
                        if (pairing == null) {
                            val nonce = NearbyTransferPairing.nonce()
                            wire.writeSecret(NearbyTransferPairing.request(nonce))
                            val receiverNonce = wire.readSecret()
                            if (!NearbyTransferPairing.validNonce(
                                    receiverNonce,
                                )
                            ) {
                                throw TransferFailure(TransferIssue.AUTHENTICATION)
                            }
                            wire.writeSecret(nonce)
                            val comparison = NearbyTransferPairing.comparison(nonce, receiverNonce, pin)
                            if (!confirmSender(operation, comparison)) throw TransferFailure(TransferIssue.TIMED_OUT)
                        } else {
                            wire.writeSecret(pairing.secret)
                            if (wire.readStatus() != 0) throw TransferFailure(TransferIssue.CODE)
                        }
                        update(operation) { it.copy(phase = TransferPhase.WAITING_APPROVAL, comparison = null) }
                        wire.writeOffer(plan.offer.forReceiver(resolved?.supportsCoverThumbnails == true))
                        val start = wire.readStatus()
                        if (start == REJECTED) throw TransferFailure(TransferIssue.DECLINED)
                        if (start == PEER_PAUSED) throw TransferFailure(TransferIssue.PEER_PAUSED)
                        if (start !in 0..plan.offer.items.size) throw TransferFailure(TransferIssue.INTERRUPTED)
                        val averageSpeed = sendFiles(operation, wire, plan, start)
                        update(operation) {
                            it.copy(phase = TransferPhase.COMPLETE, bytesPerSecond = averageSpeed)
                        }
                    }
                } catch (error: SSLHandshakeException) {
                    val issue = if (pairing == null) TransferIssue.AUTHENTICATION else TransferIssue.CODE
                    throw TransferFailure(issue, error)
                } catch (error: IOException) {
                    throw TransferFailure(TransferIssue.INTERRUPTED)
                }
            }
        }
    }

    internal fun receive() {
        launch(TransferPhase.CONNECTING, TransferDirection.RECEIVE) { operation ->
            receiving = operation
            val wifi = network.wifi() ?: throw TransferFailure(TransferIssue.WIFI)
            val tls = TransferTlsReceiver.create()
            val server = tls.listen(wifi)
            operation.use(server) {
                val noAdvertisement = { update(operation) { it.copy(discoveryFailed = true) } }
                val pin = tls.pairing.certificatePin
                val announcement = runCatching {
                    network.advertise(
                        wifi,
                        server.localPort,
                        pin,
                        registered = { name -> update(operation) { it.copy(localName = name) } },
                        failed = noAdvertisement,
                    )
                }.onFailure { noAdvertisement() }.getOrNull()
                announcement.use {
                    val endpoint = InetSocketAddress(wifi.address, server.localPort)
                    update(operation) {
                        it.copy(
                            phase = TransferPhase.LISTENING,
                            address = "${endpoint.address.hostAddress}:${endpoint.port}",
                            code = tls.pairing.displayCode,
                            incoming = null,
                            completed = 0,
                            bytes = 0,
                            kept = 0,
                        )
                    }
                    var accepted: ReceivedTransfer? = null
                    var rejectedCodes = 0
                    server.soTimeout = 600_000
                    while (state.value.phase != TransferPhase.COMPLETE) {
                        currentCoroutineContext().ensureActive()
                        val socket = try {
                            server.accept() as SSLSocket
                        } catch (_: SocketTimeoutException) {
                            throw TransferFailure(TransferIssue.TIMED_OUT)
                        }
                        operation.use(socket) connection@{
                            if (!wifi.contains(socket.inetAddress)) return@connection
                            operation.receivingSocket = socket
                            try {
                                val wire = socket.transferWire()
                                socket.soTimeout = 8_000
                                val secret = wire.readSecret()
                                val commitment = NearbyTransferPairing.readCommitment(secret)
                                if (commitment != null) {
                                    val nonce = NearbyTransferPairing.nonce()
                                    wire.writeSecret(nonce)
                                    val senderNonce = wire.readSecret()
                                    if (!NearbyTransferPairing.verify(commitment, senderNonce)) return@connection
                                    if (!operation.paused) {
                                        update(operation) {
                                            it.copy(
                                                phase = TransferPhase.PAIRING,
                                                comparison = NearbyTransferPairing.comparison(senderNonce, nonce, pin),
                                            )
                                        }
                                    }
                                } else if (!tls.pairing.matchesSecret(secret)) {
                                    wire.writeStatus(REJECTED)
                                    rejectedCodes++
                                    if (rejectedCodes >= 5) throw TransferFailure(TransferIssue.CODE)
                                    return@connection
                                } else {
                                    wire.writeStatus(0)
                                }
                                socket.soTimeout = 180_000
                                val offer = wire.readOffer()
                                if (operation.paused) {
                                    wire.writeStatus(PEER_PAUSED)
                                    return@connection
                                }
                                val previous = accepted
                                if (previous != null && previous.receipt.resume(offer) == null) {
                                    wire.writeStatus(REJECTED)
                                    update(operation) {
                                        it.copy(
                                            phase = TransferPhase.LISTENING,
                                            issue = TransferIssue.INTERRUPTED,
                                            comparison = null,
                                        )
                                    }
                                    return@connection
                                }
                                if (accepted == null) {
                                    val decision = askReceiver(operation, offer)
                                    if (!decision.allowed) {
                                        wire.writeStatus(REJECTED)
                                        update(operation) {
                                            it.copy(phase = TransferPhase.LISTENING, incoming = null, comparison = null)
                                        }
                                        return@connection
                                    }
                                    accepted = ReceivedTransfer(TransferReceipt(offer), decision.folder)
                                }
                                val batch = checkNotNull(accepted)
                                val receipt = batch.receipt
                                wire.writeStatus(receipt.next)
                                if (receipt.next < offer.items.size) {
                                    update(operation) {
                                        it.copy(phase = TransferPhase.TRANSFERRING, issue = null, comparison = null)
                                    }
                                }
                                for (index in receipt.next until offer.items.size) {
                                    var itemBytes = 0L
                                    val track = transferProgress(operation) {
                                        itemBytes += it
                                        receipt.bytes + itemBytes
                                    }
                                    val saved = storage.store(offer, index, batch.folder, wire, track) { file ->
                                        operation.savedFiles += QueuedChapterFile(
                                            -1,
                                            -1,
                                            file.uri.toString(),
                                            file.lastModified(),
                                        )
                                    }
                                    receipt.confirm(index, itemBytes, saved)
                                    update(operation) {
                                        it.copy(
                                            completed = receipt.next,
                                            bytes = receipt.bytes,
                                            kept = receipt.kept,
                                            saved = operation.savedFiles.size,
                                        )
                                    }
                                    wire.writeStatus(receipt.next)
                                }
                                update(operation) {
                                    it.copy(phase = TransferPhase.COMPLETE, issue = null, comparison = null)
                                }
                            } catch (error: CancellationException) {
                                throw error
                            } catch (error: TransferFailure) {
                                throw error
                            } catch (error: Exception) {
                                currentCoroutineContext().ensureActive()
                                val batch = accepted
                                if (batch != null) {
                                    update(operation) {
                                        it.copy(
                                            phase = if (operation.paused) {
                                                TransferPhase.PAUSED
                                            } else {
                                                TransferPhase.LISTENING
                                            },
                                            issue = TransferIssue.INTERRUPTED.takeUnless { operation.paused },
                                            bytes = batch.receipt.bytes,
                                            saved = operation.savedFiles.size,
                                            comparison = null,
                                        )
                                    }
                                } else {
                                    update(operation) {
                                        it.copy(phase = TransferPhase.LISTENING, incoming = null, comparison = null)
                                    }
                                }
                            } finally {
                                operation.receivingSocket = null
                            }
                        }
                    }
                }
            }
        }
    }

    @Synchronized
    internal fun pauseTransfer() {
        val operation = running ?: return
        val snapshot = state.value
        if (snapshot.phase != TransferPhase.TRANSFERRING) return
        mutableState.update { it.copy(phase = TransferPhase.PAUSED, issue = null) }
        if (snapshot.direction == TransferDirection.RECEIVE) {
            operation.paused = true
            runCatching { operation.receivingSocket?.close() }
        } else {
            running = null
            operation.close()
            operation.job?.cancel()
        }
    }

    @Synchronized
    internal fun resumeTransfer() {
        if (state.value.direction == TransferDirection.RECEIVE) {
            val operation = running ?: return
            if (!operation.paused) return
            operation.paused = false
            mutableState.update { it.copy(phase = TransferPhase.LISTENING, issue = null) }
        } else {
            val destination = lastDestination ?: return
            if (state.value.outgoing?.offer?.id == destination.offerId) {
                send(destination.service, destination.address, destination.code)
            }
        }
    }

    @Synchronized
    internal fun cancelTransfer(delete: Boolean) {
        val current = receiving.takeIf { state.value.direction == TransferDirection.RECEIVE }
        stop()
        receiving = null
        if (delete && current != null) {
            scope.launch(Dispatchers.IO) {
                current.job?.join()
                try {
                    context.appGraph.downloadManager.deleteQueuedFiles(current.savedFiles)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    mutableState.update {
                        if (it.phase == TransferPhase.IDLE) {
                            it.copy(phase = TransferPhase.ERROR, issue = TransferIssue.DELETE_FAILED)
                        } else {
                            it
                        }
                    }
                }
            }
        }
    }

    internal fun decide(folder: Uri?, accept: Boolean) {
        approval?.complete(ReceiveDecision(accept, folder))
    }

    internal fun confirmPeer() {
        senderConfirmation?.complete(true)
    }

    private suspend fun confirmSender(operation: TransferOperation, comparison: String): Boolean {
        val confirmation = CompletableDeferred<Boolean>()
        senderConfirmation = confirmation
        update(operation) { it.copy(phase = TransferPhase.PAIRING, comparison = comparison) }
        return try {
            withTimeoutOrNull(120_000) { confirmation.await() } == true
        } finally {
            if (senderConfirmation === confirmation) senderConfirmation = null
        }
    }

    private suspend fun askReceiver(operation: TransferOperation, offer: TransferOffer): ReceiveDecision {
        val result = CompletableDeferred<ReceiveDecision>()
        approval = result
        update(operation) { it.copy(phase = TransferPhase.REVIEW, issue = null, incoming = offer) }
        return try {
            withTimeoutOrNull(150_000) { result.await() } ?: ReceiveDecision(false, null)
        } finally {
            if (approval === result) approval = null
        }
    }

    private suspend fun sendFiles(
        operation: TransferOperation,
        wire: TransferWire,
        plan: OutgoingTransfer,
        start: Int,
    ): Double = coroutineScope {
        val resumedBytes = plan.offer.items.take(start).sumOf { item -> item.files.sumOf { it.bytes ?: 0 } }
        val bytes = AtomicLong(resumedBytes)
        update(operation) {
            it.copy(phase = TransferPhase.TRANSFERRING, completed = start, bytes = resumedBytes, bytesPerSecond = 0.0)
        }
        val startedAt = System.nanoTime()
        val speed = launch {
            var previousBytes = resumedBytes
            var previousTime = startedAt
            while (isActive) {
                delay(500)
                val sent = bytes.get()
                val now = System.nanoTime()
                val bytesPerSecond = (sent - previousBytes) * 1_000_000_000.0 / (now - previousTime)
                update(operation) { it.copy(bytes = maxOf(it.bytes, sent), bytesPerSecond = bytesPerSecond) }
                previousBytes = sent
                previousTime = now
            }
        }
        try {
            for (index in start until plan.offer.items.size) {
                val item = plan.offer.items[index]
                for ((file, uri) in item.files.zip(plan.inputs[index])) {
                    ensureActive()
                    val input = try {
                        storage.open(uri)
                    } catch (error: SecurityException) {
                        throw TransferFailure(TransferIssue.SOURCE_UNAVAILABLE, error)
                    } catch (error: IOException) {
                        throw TransferFailure(TransferIssue.SOURCE_UNAVAILABLE, error)
                    }
                    input.use { wire.sendFile(file, it) { count -> bytes.addAndGet(count.toLong()) } }
                }
                if (wire.readStatus() != index + 1) throw TransferFailure(TransferIssue.INTERRUPTED)
                update(operation) { it.copy(completed = index + 1, bytes = bytes.get()) }
            }
            (bytes.get() - resumedBytes) * 1_000_000_000.0 / (System.nanoTime() - startedAt).coerceAtLeast(1)
        } finally {
            speed.cancel()
        }
    }

    private fun transferProgress(operation: TransferOperation, increment: (Int) -> Long): (Int) -> Unit {
        var lastUpdate = 0L
        return { delta ->
            val bytes = increment(delta)
            val now = System.nanoTime()
            if (now - lastUpdate >= 150_000_000) {
                update(operation) { it.copy(bytes = bytes) }
                lastUpdate = now
            }
        }
    }

    @Synchronized
    private fun launch(
        phase: TransferPhase,
        direction: TransferDirection? = null,
        preserveProgress: Boolean = false,
        action: suspend (TransferOperation) -> Unit,
    ) {
        if (running != null) return
        val operation = TransferOperation()
        running = operation
        val session = ++nextSession
        update(operation) {
            it.copy(
                phase = phase,
                issue = null,
                direction = direction,
                session = session,
                comparison = null,
                peerName = null,
                localName = null,
                incoming = null,
                completed = if (preserveProgress) it.completed else 0,
                bytes = if (preserveProgress) it.bytes else 0,
                bytesPerSecond = 0.0,
                kept = 0,
                saved = 0,
                canRetry = direction == TransferDirection.SEND,
            )
        }
        if (direction != null) {
            try {
                WifiTransferService.start(context, session)
            } catch (error: RuntimeException) {
                logcat(LogPriority.WARN) { "Could not start Wi-Fi transfer service: ${error.javaClass.simpleName}" }
                running = null
                mutableState.update { it.copy(phase = TransferPhase.ERROR, issue = TransferIssue.SERVICE_BLOCKED) }
                return
            }
        }
        operation.job = scope.launch(Dispatchers.IO) {
            try {
                action(operation)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val issue = (error as? TransferFailure)?.issue ?: TransferIssue.FAILED
                logcat(LogPriority.WARN) {
                    val cause = error.cause ?: error
                    "Wi-Fi transfer ${state.value.phase} failed: $issue (${cause.javaClass.simpleName})"
                }
                update(operation) {
                    it.copy(
                        phase = TransferPhase.ERROR,
                        issue = issue,
                    )
                }
            } finally {
                operation.close()
                finish(operation)
            }
        }
    }

    @Synchronized
    private fun finish(operation: TransferOperation) {
        if (running === operation) running = null
    }

    private fun update(operation: TransferOperation, change: (WifiTransferState) -> WifiTransferState) {
        mutableState.update { if (running === operation) change(it) else it }
    }

    @Synchronized
    internal fun stop(session: Long? = null, failure: TransferIssue? = null) {
        if (session != null && state.value.session != session) return
        val operation = running
        running = null
        operation?.close()
        operation?.job?.cancel()
        approval?.cancel()
        approval = null
        senderConfirmation?.cancel()
        senderConfirmation = null
        mutableState.update {
            if (failure != null) {
                it.copy(phase = TransferPhase.ERROR, issue = failure, comparison = null)
            } else {
                WifiTransferState(outgoing = it.outgoing, peers = it.peers, discoveryFailed = it.discoveryFailed)
            }
        }
    }

    internal fun clear() {
        stop()
        stopDiscovery()
        mutableState.update { it.copy(outgoing = null) }
    }
}

private const val REJECTED = -1
private const val PEER_PAUSED = -2

private data class TransferDestination(
    val service: NsdServiceInfo?,
    val address: String,
    val code: String,
    val offerId: String,
)
private data class ReceiveDecision(val allowed: Boolean, val folder: Uri?)
private data class ReceivedTransfer(
    val receipt: TransferReceipt,
    val folder: Uri?,
)

private class TransferFailure(val issue: TransferIssue, cause: Throwable? = null) : Exception(cause)

private class TransferOperation : Closeable {
    var job: Job? = null

    @Volatile var paused = false

    @Volatile var receivingSocket: SSLSocket? = null
    val savedFiles = mutableListOf<QueuedChapterFile>()
    private val sockets = mutableSetOf<Closeable>()
    private var closed = false

    suspend fun withPeerConnection(
        link: WifiLink,
        endpoints: List<InetSocketAddress>,
        transfer: suspend (Socket, InetSocketAddress) -> Unit,
    ) {
        var lastFailure: IOException? = null
        val connectTimeout = 8_000 / endpoints.size
        for (peer in endpoints) {
            currentCoroutineContext().ensureActive()
            val raw = try {
                link.createTransferSocket()
            } catch (error: IOException) {
                throw TransferFailure(TransferIssue.PEER_UNREACHABLE, error)
            } catch (error: SecurityException) {
                throw TransferFailure(TransferIssue.PEER_UNREACHABLE, error)
            }
            val connected = use(raw) {
                try {
                    raw.connect(peer, connectTimeout)
                } catch (error: IOException) {
                    lastFailure = error
                    return@use false
                } catch (error: SecurityException) {
                    throw TransferFailure(TransferIssue.PEER_UNREACHABLE, error)
                }
                transfer(raw, peer)
                true
            }
            if (connected) return
        }
        throw TransferFailure(TransferIssue.PEER_UNREACHABLE, lastFailure)
    }

    suspend fun <T : Closeable, R> use(resource: T, action: suspend (T) -> R): R {
        synchronized(this) {
            if (closed) {
                resource.close()
                throw CancellationException("Transfer stopped")
            }
            sockets += resource
        }
        return try {
            resource.use { action(it) }
        } finally {
            synchronized(this) { sockets -= resource }
        }
    }

    @Synchronized
    override fun close() {
        closed = true
        sockets.forEach { runCatching { it.close() } }
        sockets.clear()
    }
}
