package eu.kanade.tachiyomi.ui.transfer

import android.content.Context
import android.net.Uri
import android.net.nsd.NsdServiceInfo
import eu.kanade.tachiyomi.data.transfer.LanTransferStorage
import eu.kanade.tachiyomi.data.transfer.MangaTransferEdition
import eu.kanade.tachiyomi.data.transfer.OutgoingTransfer
import eu.kanade.tachiyomi.data.transfer.TransferOffer
import eu.kanade.tachiyomi.data.transfer.TransferPairing
import eu.kanade.tachiyomi.data.transfer.TransferReceipt
import eu.kanade.tachiyomi.data.transfer.TransferTlsReceiver
import eu.kanade.tachiyomi.data.transfer.WifiTransferNetwork
import eu.kanade.tachiyomi.data.transfer.transferClientTls
import eu.kanade.tachiyomi.data.transfer.transferWire
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.io.IOException
import java.net.InetSocketAddress
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket

internal enum class TransferPhase { IDLE, PREPARING, CONNECTING, LISTENING, REVIEW, TRANSFERRING, COMPLETE, ERROR }

internal enum class TransferIssue { NO_FILES, WIFI, ADDRESS, CODE, DECLINED, INTERRUPTED, FAILED }

internal data class WifiTransferState(
    val phase: TransferPhase = TransferPhase.IDLE,
    val issue: TransferIssue? = null,
    val peers: List<NsdServiceInfo> = emptyList(),
    val outgoing: OutgoingTransfer? = null,
    val incoming: TransferOffer? = null,
    val address: String? = null,
    val code: String? = null,
    val completed: Int = 0,
    val bytes: Long = 0,
    val kept: Int = 0,
)

internal class WifiTransferController(context: Context, private val scope: CoroutineScope) : Closeable {
    private val storage = LanTransferStorage(context)
    private val network = WifiTransferNetwork(context)
    private val mutableState = MutableStateFlow(WifiTransferState())
    val state = mutableState.asStateFlow()

    private var discovery: Closeable? = null

    @Volatile private var running: TransferOperation? = null

    @Volatile private var approval: CompletableDeferred<ReceiveDecision>? = null

    fun discover() {
        if (discovery != null) return
        discovery = runCatching {
            network.discover({ peers -> mutableState.update { it.copy(peers = peers) } }, failed = {})
        }.getOrNull()
    }

    fun prepareFiles(uris: List<Uri>) = prepare { storage.files(uris) }

    fun prepareManga(ids: Set<Long>, edition: MangaTransferEdition) = prepare { storage.library(ids, edition) }

    private fun prepare(buildOffer: suspend () -> OutgoingTransfer) {
        launch(TransferPhase.PREPARING) { operation ->
            update(operation) { it.copy(outgoing = null, completed = 0, bytes = 0) }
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

    fun send(service: NsdServiceInfo?, address: String, code: String) {
        val plan = state.value.outgoing?.takeIf { it.offer.items.isNotEmpty() } ?: return
        val pairing = TransferPairing.parse(code)
        if (pairing == null) {
            mutableState.update { it.copy(issue = TransferIssue.CODE) }
            return
        }
        launch(TransferPhase.CONNECTING) { operation ->
            val wifi = network.wifi() ?: throw TransferFailure(TransferIssue.WIFI)
            val peer = if (service == null) wifi.manualEndpoint(address) else network.resolve(service, wifi)
            if (peer == null) throw TransferFailure(TransferIssue.ADDRESS)
            val raw = wifi.network.socketFactory.createSocket()
            operation.use(raw) {
                raw.connect(peer, 8_000)
                raw.soTimeout = 8_000
                try {
                    transferClientTls(raw, peer, pairing).use { socket ->
                        val wire = socket.transferWire()
                        wire.writeSecret(pairing.secret)
                        if (wire.readStatus() != 0) throw TransferFailure(TransferIssue.CODE)
                        wire.writeOffer(plan.offer)
                        val start = wire.readStatus()
                        if (start == REJECTED) throw TransferFailure(TransferIssue.DECLINED)
                        if (start !in 0..plan.offer.items.size) throw TransferFailure(TransferIssue.INTERRUPTED)
                        var bytes = plan.offer.items.take(start).sumOf { item -> item.files.sumOf { it.bytes ?: 0 } }
                        update(operation) {
                            it.copy(phase = TransferPhase.TRANSFERRING, completed = start, bytes = bytes)
                        }
                        val track = transferProgress(operation) {
                            bytes += it
                            bytes
                        }
                        for (index in start until plan.offer.items.size) {
                            val item = plan.offer.items[index]
                            for ((file, uri) in item.files.zip(plan.inputs[index])) {
                                currentCoroutineContext().ensureActive()
                                storage.open(uri).use { wire.sendFile(file, it, track) }
                            }
                            if (wire.readStatus() != index + 1) throw TransferFailure(TransferIssue.INTERRUPTED)
                            update(operation) { it.copy(completed = index + 1, bytes = bytes) }
                        }
                        update(operation) { it.copy(phase = TransferPhase.COMPLETE) }
                    }
                } catch (error: SSLHandshakeException) {
                    throw TransferFailure(TransferIssue.CODE)
                } catch (error: IOException) {
                    throw TransferFailure(TransferIssue.INTERRUPTED)
                }
            }
        }
    }

    fun receive() {
        launch(TransferPhase.CONNECTING) { operation ->
            val wifi = network.wifi() ?: throw TransferFailure(TransferIssue.WIFI)
            val tls = TransferTlsReceiver.create()
            val server = tls.listen(wifi)
            operation.use(server) {
                val announcement = runCatching { network.advertise(server.localPort, failed = {}) }.getOrNull()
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
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val socket = server.accept() as SSLSocket
                        operation.use(socket) connection@{
                            if (!wifi.contains(socket.inetAddress)) return@connection
                            try {
                                socket.soTimeout = 8_000
                                val wire = socket.transferWire()
                                socket.soTimeout = 8_000
                                if (!tls.pairing.matchesSecret(wire.readSecret())) {
                                    wire.writeStatus(REJECTED)
                                    rejectedCodes++
                                    if (rejectedCodes >= 5) throw TransferFailure(TransferIssue.CODE)
                                    return@connection
                                }
                                socket.soTimeout = 180_000
                                wire.writeStatus(0)
                                val offer = wire.readOffer()
                                val previous = accepted
                                if (previous != null && previous.receipt.resume(offer) == null) {
                                    wire.writeStatus(REJECTED)
                                    return@connection
                                }
                                if (accepted == null) {
                                    val decision = askReceiver(operation, offer)
                                    if (!decision.allowed) {
                                        wire.writeStatus(REJECTED)
                                        update(operation) { it.copy(phase = TransferPhase.LISTENING, incoming = null) }
                                        return@connection
                                    }
                                    accepted = ReceivedTransfer(TransferReceipt(offer), decision.folder)
                                }
                                val batch = checkNotNull(accepted)
                                val receipt = batch.receipt
                                wire.writeStatus(receipt.next)
                                if (receipt.next < offer.items.size) {
                                    update(operation) { it.copy(phase = TransferPhase.TRANSFERRING, issue = null) }
                                }
                                for (index in receipt.next until offer.items.size) {
                                    var itemBytes = 0L
                                    val track = transferProgress(operation) {
                                        itemBytes += it
                                        receipt.bytes + itemBytes
                                    }
                                    val saved = storage.store(offer, index, batch.folder, wire, track)
                                    receipt.confirm(index, itemBytes, saved)
                                    update(operation) {
                                        it.copy(completed = receipt.next, bytes = receipt.bytes, kept = receipt.kept)
                                    }
                                    wire.writeStatus(receipt.next)
                                }
                                update(operation) { it.copy(phase = TransferPhase.COMPLETE, issue = null) }
                            } catch (error: CancellationException) {
                                throw error
                            } catch (error: TransferFailure) {
                                throw error
                            } catch (error: Exception) {
                                currentCoroutineContext().ensureActive()
                                val batch = accepted
                                if (batch != null) {
                                    val complete = batch.receipt.next == batch.receipt.offer.items.size
                                    update(operation) {
                                        it.copy(
                                            phase = if (complete) TransferPhase.COMPLETE else TransferPhase.LISTENING,
                                            issue = TransferIssue.INTERRUPTED.takeUnless { complete },
                                            bytes = batch.receipt.bytes,
                                        )
                                    }
                                } else {
                                    update(operation) { it.copy(phase = TransferPhase.LISTENING, incoming = null) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    fun decide(folder: Uri?, accept: Boolean) {
        approval?.complete(ReceiveDecision(accept, folder))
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
    private fun launch(phase: TransferPhase, action: suspend (TransferOperation) -> Unit) {
        if (running != null) return
        val operation = TransferOperation()
        running = operation
        update(operation) { it.copy(phase = phase, issue = null) }
        operation.job = scope.launch(Dispatchers.IO) {
            try {
                action(operation)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                update(operation) {
                    it.copy(
                        phase = TransferPhase.ERROR,
                        issue =
                        (error as? TransferFailure)?.issue ?: TransferIssue.FAILED,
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
    fun stop() {
        val operation = running
        running = null
        operation?.close()
        operation?.job?.cancel()
        approval?.cancel()
        approval = null
        mutableState.update {
            WifiTransferState(outgoing = it.outgoing, peers = it.peers)
        }
    }

    fun clear() {
        stop()
        discovery?.close()
        discovery = null
        mutableState.update { it.copy(outgoing = null, peers = emptyList()) }
    }

    override fun close() {
        stop()
        discovery?.close()
        discovery = null
    }
}

private const val REJECTED = -1
private data class ReceiveDecision(val allowed: Boolean, val folder: Uri?)
private data class ReceivedTransfer(
    val receipt: TransferReceipt,
    val folder: Uri?,
)

private class TransferFailure(val issue: TransferIssue) : Exception()

private class TransferOperation : Closeable {
    var job: Job? = null
    private val sockets = mutableSetOf<Closeable>()
    private var closed = false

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
