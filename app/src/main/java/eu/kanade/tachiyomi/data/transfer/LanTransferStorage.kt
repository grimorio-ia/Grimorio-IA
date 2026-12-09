package eu.kanade.tachiyomi.data.transfer

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.download.ai.aiChapterDirectory
import eu.kanade.tachiyomi.source.model.UpdateStrategy
import eu.kanade.tachiyomi.ui.export.chapterPages
import eu.kanade.tachiyomi.ui.export.findChapterFile
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import mihon.app.di.appGraph
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.source.local.LocalSource
import tachiyomi.source.local.isLocal
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest
import java.util.UUID
import kotlin.time.Clock

internal data class OutgoingTransfer(
    val offer: TransferOffer,
    val inputs: List<List<Uri>>,
    val missing: List<MissingTransferChapter> = emptyList(),
    val covers: List<Manga> = emptyList(),
)

internal data class MissingTransferChapter(val manga: String, val chapter: String, val edition: TransferEdition)

internal enum class MangaTransferEdition { ORIGINAL, ENHANCED, BOTH }

internal class LanTransferStorage(private val context: Context) {
    private val graph get() = context.appGraph
    private val resolver get() = context.contentResolver

    fun files(uris: List<Uri>): OutgoingTransfer {
        val descriptions = uris.map { uri ->
            val fallback = uri.lastPathSegment?.substringAfterLast('/') ?: "file"
            val descriptor = resolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
            )
                ?.use { cursor ->
                    if (!cursor.moveToFirst()) return@use null
                    val name = cursor.getString(0) ?: fallback
                    val size = if (cursor.isNull(1)) null else cursor.getLong(1).takeIf { it >= 0L }
                    TransferFile(transferFileName(name), size, resolver.getType(uri))
                }
            TransferItem(listOf(descriptor ?: TransferFile(transferFileName(fallback), null, resolver.getType(uri))))
        }
        return OutgoingTransfer(TransferOffer(UUID.randomUUID().toString(), items = descriptions), uris.map(::listOf))
    }

    suspend fun folder(tree: Uri): OutgoingTransfer {
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        val root = DocumentsContract.buildDocumentUriUsingTree(tree, rootId)
        val name = requireNotNull(
            resolver.query(root, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            },
        )
        val files = mutableListOf<TransferFile>()
        val inputs = mutableListOf<Uri>()
        val subfolders = mutableListOf<List<String>>()
        val visited = hashSetOf(rootId)
        val caller = currentCoroutineContext()
        val columns = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE,
        )

        fun scan(id: String, parent: List<String>) {
            caller.ensureActive()
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id)
            val directories = mutableListOf<Pair<String, List<String>>>()
            val query = resolver.query(children, columns, null, null, null)
                ?: throw IOException("Folder is unavailable")
            query.use { cursor ->
                if (cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING) ||
                    !cursor.extras.getString(DocumentsContract.EXTRA_ERROR).isNullOrEmpty()
                ) {
                    throw IOException("Folder provider did not return a complete listing")
                }
                while (cursor.moveToNext()) {
                    caller.ensureActive()
                    val childId = requireNotNull(cursor.getString(0))
                    val childName = transferFileName(requireNotNull(cursor.getString(1)))
                    val mime = cursor.getString(2)
                    if (mime == Document.MIME_TYPE_DIR) {
                        val path = parent + childName
                        require(path.size <= MAX_TRANSFER_FOLDER_DEPTH && subfolders.size < MAX_TRANSFER_FOLDERS)
                        check(visited.add(childId)) { "Repeated folder ID in the transfer" }
                        subfolders.add(path)
                        directories.add(childId to path)
                    } else {
                        require(files.size < MAX_TRANSFER_FILES)
                        val size = if (cursor.isNull(3)) null else cursor.getLong(3).takeIf { it >= 0 }
                        files.add(TransferFile(childName, size, mime, parent))
                        inputs.add(DocumentsContract.buildDocumentUriUsingTree(tree, childId))
                    }
                }
            }
            directories.forEach { (child, path) -> scan(child, path) }
        }

        scan(rootId, emptyList())
        val item = TransferItem(files, directory = true, folder = TransferFolder(transferFileName(name), subfolders))
        return OutgoingTransfer(TransferOffer(UUID.randomUUID().toString(), items = listOf(item)), listOf(inputs))
    }

    suspend fun library(ids: Set<Long>, edition: MangaTransferEdition): OutgoingTransfer {
        val works = mutableListOf<TransferManga>()
        val covers = mutableListOf<Manga>()
        var coverBytesLeft = MAX_TRANSFER_COVERS_TOTAL_CHARS
        val items = mutableListOf<TransferItem>()
        val inputs = mutableListOf<List<Uri>>()
        val missing = mutableListOf<MissingTransferChapter>()
        val editions = when (edition) {
            MangaTransferEdition.ORIGINAL -> listOf(TransferEdition.ORIGINAL)
            MangaTransferEdition.ENHANCED -> listOf(TransferEdition.ENHANCED)
            MangaTransferEdition.BOTH -> listOf(TransferEdition.ORIGINAL, TransferEdition.ENHANCED)
        }
        for (manga in graph.getFavorites.await().filter { it.id in ids }) {
            currentCoroutineContext().ensureActive()
            val source = graph.sourceManager.getOrStub(manga.source)
            val mangaIndex = works.size
            val chapters = graph.getChaptersByMangaId.await(manga.id).sortedByDescending { it.sourceOrder }
            val localDirectory = if (manga.isLocal()) {
                graph.storageManager.getLocalSourceDirectory()?.findFile(
                    manga.url,
                )
            } else {
                null
            }
            for (chapter in chapters) {
                for (kind in editions) {
                    currentCoroutineContext().ensureActive()
                    val file = if (manga.isLocal()) {
                        val chapterFile = localDirectory?.findFile(chapter.url.substringAfterLast('/'))
                        chapterFile?.takeIf {
                            val filename = it.name.orEmpty().let { name ->
                                if (it.isFile) name.substringBeforeLast('.') else name
                            }
                            (kind == TransferEdition.ENHANCED) == filename.endsWith(" [IA]")
                        }
                    } else {
                        findChapterFile(context, manga, source, chapter, kind == TransferEdition.ENHANCED)
                    }
                    val files = when {
                        file == null -> emptyList()
                        file.isFile && file.length() != 0L -> listOf(file)
                        file.isDirectory -> {
                            val pages = file.chapterPages()
                            if (pages.isEmpty()) {
                                emptyList()
                            } else {
                                pages + listOfNotNull(file.findFile("ComicInfo.xml")?.takeIf { it.isFile })
                            }
                        }
                        else -> emptyList()
                    }
                    if (files.isEmpty()) {
                        missing += MissingTransferChapter(manga.title, chapter.name, kind)
                        continue
                    }
                    val chapterTitle = if (manga.isLocal()) chapter.name.removeSuffix(" [IA]") else chapter.name
                    items += TransferItem(
                        files = files.map {
                            TransferFile(
                                transferFileName(it.name.orEmpty()),
                                it.length().takeIf { size ->
                                    size >=
                                        0L
                                },
                            )
                        },
                        edition = kind,
                        manga = mangaIndex,
                        chapter = TransferChapter(
                            chapter.url,
                            chapterTitle.take(500),
                            chapter.scanlator,
                            chapter.chapterNumber.takeIf(Double::isFinite) ?: -1.0,
                            chapter.sourceOrder,
                        ),
                        directory = checkNotNull(file).isDirectory,
                    )
                    inputs += files.map { it.uri }
                }
            }
            if (items.lastOrNull()?.manga == mangaIndex) {
                covers += manga
                val cover = if (coverBytesLeft > 0) {
                    thumbnailForTransfer(context, manga)?.takeIf { it.length <= coverBytesLeft }
                } else {
                    null
                }
                coverBytesLeft -= cover?.length ?: 0
                works +=
                    TransferManga(
                        manga.source,
                        manga.url,
                        manga.title.take(500),
                        manga.author,
                        manga.artist,
                        manga.description?.take(2_000),
                        coverThumbnail = cover,
                    )
            }
        }
        return OutgoingTransfer(
            TransferOffer(UUID.randomUUID().toString(), works = works, items = items),
            inputs,
            missing,
            covers,
        )
    }

    fun open(uri: Uri) = resolver.openInputStream(uri)?.buffered() ?: throw IOException("Source file unavailable")

    /** Returns whether new bytes were committed. Existing chapter editions are retained. */
    suspend fun store(
        offer: TransferOffer,
        index: Int,
        destination: Uri?,
        wire: TransferWire,
        progress: (Int) -> Unit,
        onSaved: (UniFile) -> Unit,
    ): Boolean {
        val item = offer.items[index]
        if (item.edition == TransferEdition.FILE) {
            val directory = requireNotNull(UniFile.fromUri(context, requireNotNull(destination)))
            if (!directory.isDirectory || !directory.canWrite()) throw IOException("Receive folder is unavailable")
            return saveItem(directory, item.displayName, item, wire, progress, onSaved)
        }

        val work = offer.works[requireNotNull(item.manga)]
        val details = requireNotNull(item.chapter)
        val source = graph.sourceManager.get(work.source)?.takeUnless { it.isLocal() }
        val now = Clock.System.now()
        val manga = findOrCreateManga(work, source?.id, now)
        val chapterRepository = graph.chapterRepository
        val provider = graph.downloadProvider
        val enhanced = item.edition == TransferEdition.ENHANCED
        val extension = item.files.singleOrNull()?.name?.substringAfterLast('.', "")?.lowercase()
        val chapter = if (source == null) {
            val marker = if (enhanced) " [IA]" else ""
            val chapterName = transferFileName(details.title.take(45) + " · " + transferKey(details.url) + marker)
            val basename = if (item.directory) chapterName else "$chapterName.$extension"
            Chapter.create().copy(mangaId = manga.id, name = details.title + marker, url = "${manga.url}/$basename")
        } else {
            chapterRepository.getChapterByUrlAndMangaId(details.url, manga.id)
                ?: Chapter.create().copy(mangaId = manga.id, name = details.title, url = details.url)
        }
        val targetChapter = if (chapter.id >= 0) {
            chapter
        } else {
            chapter.copy(
                scanlator = details.scanlator,
                chapterNumber = details.number,
                sourceOrder = details.order,
                dateFetch = now,
            )
        }

        val created = if (source == null) {
            val root = requireNotNull(graph.storageManager.getLocalSourceDirectory())
            val folder = requireNotNull(root.createDirectory(manga.url))
            val filename = targetChapter.url.substringAfterLast('/')
            saveChapter(folder, filename, item, wire, progress, onSaved) { folder.findFile(filename) }
        } else {
            val root = provider.getMangaDir(manga.title, source).getOrThrow()
            val folder = if (enhanced) {
                requireNotNull(provider.aiChapterDirectory(manga, targetChapter, source, create = true))
            } else {
                root
            }
            val name = provider.getChapterDirName(targetChapter.name, targetChapter.scanlator, targetChapter.url)
            val filename = when {
                enhanced -> "${System.currentTimeMillis().toString().padStart(16, '0')}-${UUID.randomUUID()}.cbz"
                item.directory -> name
                else -> "$name.cbz"
            }
            val written = saveChapter(folder, filename, item, wire, progress, onSaved) {
                findChapterFile(context, manga, source, targetChapter, enhanced)
            }
            graph.downloadCache.addChapter(name, root, manga, enhanced = enhanced)
            written
        }
        if (chapterRepository.getChapterByUrlAndMangaId(targetChapter.url, manga.id) == null) {
            chapterRepository.updateFromRemote(emptyList(), listOf(targetChapter), emptyList())
        }
        if (!manga.favorite) check(graph.mangaRepository.update(MangaUpdate(manga.id) { favoriteAt = now }))
        return created
    }

    private suspend fun findOrCreateManga(work: TransferManga, source: Long?, now: kotlin.time.Instant): Manga {
        val id = source ?: LocalSource.ID
        val repository = graph.mangaRepository
        if (id == LocalSource.ID && work.source == LocalSource.ID) {
            repository.getMangaByUrlAndSourceId(work.url, id)?.let { return it }
        }
        val url = if (source !=
            null
        ) {
            work.url
        } else {
            transferFileName(work.title.take(45) + "-" + transferKey("${work.source}:${work.url}"))
        }
        return repository.getMangaByUrlAndSourceId(url, id) ?: repository.insertNetworkManga(
            listOf(
                Manga.create().copy(
                    source = id,
                    url = url,
                    title = work.title,
                    author = work.author,
                    artist = work.artist,
                    description = work.description,
                    initialized = true,
                    lastUpdate = now,
                    updateStrategy = if (source ==
                        null
                    ) {
                        UpdateStrategy.ONLY_FETCH_ONCE
                    } else {
                        UpdateStrategy.ALWAYS_UPDATE
                    },
                ),
            ),
        ).single()
    }

    private suspend fun saveChapter(
        folder: UniFile,
        name: String,
        item: TransferItem,
        wire: TransferWire,
        progress: (Int) -> Unit,
        onSaved: (UniFile) -> Unit,
        existing: suspend () -> UniFile?,
    ): Boolean {
        if (existing() != null) {
            item.files.forEach { wire.receiveFile(it, DiscardTransfer, progress) }
            return false
        }
        return saveItem(folder, name, item, wire, progress, onSaved, existing)
    }

    private suspend fun saveItem(
        folder: UniFile,
        name: String,
        item: TransferItem,
        wire: TransferWire,
        progress: (Int) -> Unit,
        onSaved: (UniFile) -> Unit,
        existing: suspend () -> UniFile? = { null },
    ): Boolean {
        val pendingName = ".transfer-${UUID.randomUUID()}.part"
        val pending = if (item.directory) folder.createDirectory(pendingName) else folder.createFile(pendingName)
        pending ?: throw IOException("Unable to create a temporary file")
        var committed = false
        try {
            val directories = mutableMapOf(emptyList<String>() to pending)
            item.folder?.subfolders?.sortedBy { it.size }?.forEach { path ->
                currentCoroutineContext().ensureActive()
                val parent = directories.getValue(path.dropLast(1))
                val childName = path.last()
                val child = createFolderEntry(parent, childName, Document.MIME_TYPE_DIR)
                directories[path] = child
            }
            for (file in item.files) {
                currentCoroutineContext().ensureActive()
                val target = when {
                    item.folder != null -> {
                        val extension = file.name.substringAfterLast('.', "").lowercase()
                        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
                            ?: "application/octet-stream"
                        createFolderEntry(directories.getValue(file.parent), file.name, mime)
                    }
                    item.directory -> requireNotNull(pending.createFile(file.name))
                    else -> pending
                }
                target.openOutputStream().buffered().use { output -> wire.receiveFile(file, output, progress) }
            }
            if (existing() != null) return false
            val finalName = if (item.edition == TransferEdition.FILE) {
                freeFileName(folder, name, item.directory)
            } else {
                name
            }
            if (!pending.renameTo(finalName)) throw IOException("Unable to save the completed transfer")
            committed = true
            (folder.findFile(finalName) ?: pending).let(onSaved)
            return true
        } finally {
            if (!committed) pending.delete()
        }
    }

    private fun createFolderEntry(parent: UniFile, name: String, mime: String): UniFile {
        val uri = checkNotNull(DocumentsContract.createDocument(resolver, parent.uri, mime, name))
        val entry = checkNotNull(UniFile.fromUri(context, uri))
        check(entry.name == name && entry.isDirectory == (mime == Document.MIME_TYPE_DIR))
        return entry
    }

    private fun freeFileName(folder: UniFile, name: String, directory: Boolean): String {
        val extension = name.substringAfterLast('.', "")
        val suffix = if (!directory && '.' in name && !name.startsWith('.')) ".$extension" else ""
        val base = name.removeSuffix(suffix)
        var candidate = name
        var number = 2
        val names = folder.listFiles().orEmpty().mapNotNull { it.name?.lowercase() }.toHashSet()
        while (candidate.lowercase() in names) {
            candidate = "$base ($number)$suffix"
            number++
        }
        return candidate
    }

    private fun transferKey(value: String) = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray()).take(8).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
}

private object DiscardTransfer : OutputStream() {
    override fun write(value: Int) = Unit
    override fun write(bytes: ByteArray, offset: Int, length: Int) = Unit
}
