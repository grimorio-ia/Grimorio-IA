package eu.kanade.tachiyomi.data.download.ai

import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.source.Source
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga

internal const val AI_DOWNLOAD_DIRECTORY = ".mihon-ai"

private val archiveName = Regex("[0-9]{16}-[a-f0-9-]+\\.cbz")

internal fun UniFile.aiArchives(): List<UniFile> = listFiles().orEmpty()
    .filter { it.isFile && archiveName.matches(it.name.orEmpty()) }
    .sortedByDescending { it.name }

internal suspend fun DownloadProvider.aiChapterDirectory(
    manga: Manga,
    chapter: Chapter,
    source: Source,
    create: Boolean = false,
): UniFile? {
    val chapterName = getChapterDirName(chapter.name, chapter.scanlator, chapter.url)
    if (create) {
        return getMangaDir(manga.title, source).getOrThrow()
            .createDirectory(AI_DOWNLOAD_DIRECTORY)?.createDirectory(chapterName)
    }
    return aiChapterDirectories(manga.title, chapter.name, chapter.scanlator, chapter.url, source).firstOrNull()
}

internal suspend fun DownloadProvider.aiChapterDirectories(
    mangaTitle: String,
    chapterName: String,
    chapterScanlator: String?,
    chapterUrl: String,
    source: Source,
): List<UniFile> {
    val downloads = findMangaDir(mangaTitle, source)?.findFile(AI_DOWNLOAD_DIRECTORY) ?: return emptyList()
    return getValidChapterDirNames(chapterName, chapterScanlator, chapterUrl)
        .asSequence()
        .distinct()
        .mapNotNull(downloads::findFile)
        .filter { it.isDirectory }
        .toList()
}

internal suspend fun DownloadProvider.findAiArchive(
    mangaTitle: String,
    chapterName: String,
    chapterScanlator: String?,
    chapterUrl: String,
    source: Source,
): UniFile? {
    return aiChapterDirectories(mangaTitle, chapterName, chapterScanlator, chapterUrl, source)
        .asSequence()
        .flatMap { it.aiArchives().asSequence() }
        .maxByOrNull { it.name.orEmpty() }
}
