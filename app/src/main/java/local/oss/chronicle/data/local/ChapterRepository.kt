package local.oss.chronicle.data.local

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import local.oss.chronicle.BuildConfig
import local.oss.chronicle.data.model.Chapter
import local.oss.chronicle.data.model.MediaItemTrack
import local.oss.chronicle.data.model.asChapter
import local.oss.chronicle.data.model.filterTransitionMarkers
import local.oss.chronicle.data.sources.emby.EmbyApiFactory
import local.oss.chronicle.data.sources.emby.toChapters
import local.oss.chronicle.data.sources.plex.PlexPrefsRepo
import local.oss.chronicle.data.sources.plex.ScopedPlexServiceFactory
import local.oss.chronicle.data.sources.plex.ServerConnectionResolver
import local.oss.chronicle.data.sources.plex.model.toChapter
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * A repository abstracting all [Chapter]s
 *
 * TODO: this is a work in progress- usage is not recommended. Eventually we will silently move
 *       all chapters from being an attribute of [Audiobook] into this repo
 *
 * */
interface IChapterRepository {
    /**
     * Loads m4b chapter data and any other audiobook details which are not loaded in by default
     * by [BookRepository] or [TrackRepository] and saves results to the DB
     */
    suspend fun loadChapterData(
        bookId: String,
        isAudiobookCached: Boolean,
        tracks: List<MediaItemTrack>,
    )
}

@Singleton
class ChapterRepository
    @Inject
    constructor(
        private val chapterDao: ChapterDao,
        private val prefsRepo: PrefsRepo,
        private val plexPrefsRepo: PlexPrefsRepo,
        private val scopedPlexServiceFactory: ScopedPlexServiceFactory,
        private val serverConnectionResolver: ServerConnectionResolver,
        private val libraryRepository: LibraryRepository,
        private val embyApiFactory: EmbyApiFactory,
    ) : IChapterRepository {
        override suspend fun loadChapterData(
            bookId: String,
            isAudiobookCached: Boolean,
            tracks: List<MediaItemTrack>,
        ) = withContext(Dispatchers.IO) {
            if (tracks.isNotEmpty() && tracks.all { it.id.startsWith("emby:") }) {
                loadEmbyChapterData(bookId, isAudiobookCached, tracks)
                return@withContext
            }
            Timber.i("Loading chapter data for book $bookId with tracks: $tracks")
            val chapters: List<Chapter> =
                try {
                    tracks.flatMap { track ->
                        // Extract numeric ID for Plex API call
                        val numericTrackId =
                            track.id.removePrefix("plex:").toIntOrNull()
                                ?: return@flatMap emptyList()

                        // Get libraryId from the track
                        val libraryId = track.libraryId
                        if (libraryId.isEmpty()) {
                            Timber.w("Track ${track.id} has no libraryId, skipping chapter load")
                            return@flatMap emptyList()
                        }

                        // Resolve the server connection for this library
                        val connection = serverConnectionResolver.resolve(libraryId)

                        // Validate connection has required fields
                        if (connection.serverUrl == null || connection.authToken == null) {
                            Timber.e("No valid server connection for library $libraryId (track ${track.id})")
                            return@flatMap emptyList()
                        }

                        // Get/create a scoped PlexMediaService for this server
                        val scopedService = scopedPlexServiceFactory.getOrCreateService(connection)

                        val networkChapters =
                            scopedService.retrieveChapterInfo(numericTrackId)
                                .plexMediaContainer.metadata.firstOrNull()?.plexChapters
                        if (BuildConfig.DEBUG) {
                            // prevent networkChapters from toString()ing and being slow even if timber
                            // tree isn't attached in the release build
                            Timber.i("Network chapters: $networkChapters")
                        }
                        // If no chapters for this track, make a chapter from the current track
                        networkChapters?.map { plexChapter ->
                            plexChapter.toChapter(
                                trackId = track.id,
                                trackDiscNumber = track.discNumber,
                                downloaded = isAudiobookCached,
                                bookId = bookId,
                            )
                        }?.filterTransitionMarkers().takeIf { !it.isNullOrEmpty() }
                            ?: listOf(track.asChapter(0L, bookId))
                    }.sorted()
                } catch (t: Throwable) {
                    Timber.e("Failed to load chapters: $t")
                    emptyList()
                }
            // Delete existing chapters for this book to prevent duplicates
            // (uid auto-generation means OnConflictStrategy.REPLACE won't detect duplicates)
            chapterDao.deleteByBookId(bookId)
            chapterDao.insertAll(chapters)
        }

        /**
         * Emby equivalent of the Plex path above. Emby only returns chapters when asked for them
         * per item (`Fields=Chapters`), so each track is fetched individually. A track with no
         * chapters becomes a single chapter, matching the Plex behaviour.
         *
         * Unlike the Plex path, a network failure leaves the chapters already in the database
         * untouched, so opening a book offline doesn't wipe them.
         */
        private suspend fun loadEmbyChapterData(
            bookId: String,
            isAudiobookCached: Boolean,
            tracks: List<MediaItemTrack>,
        ) {
            Timber.i("Loading Emby chapter data for book $bookId (${tracks.size} tracks)")
            val chapters: List<Chapter> =
                try {
                    tracks
                        .sortedWith(compareBy({ it.discNumber }, { it.index }))
                        .flatMap { track ->
                            val libraryId = track.libraryId
                            val library =
                                libraryRepository.getLibraryById(libraryId)
                                    ?: error("Library $libraryId not found for track ${track.id}")
                            val connection = serverConnectionResolver.resolve(libraryId)
                            val serverUrl = connection.serverUrl ?: error("No server URL for library $libraryId")
                            val authToken = connection.authToken ?: error("No auth token for library $libraryId")
                            // Emby account ids look like emby:account:{serverId}:{userId}
                            val userId = library.accountId.substringAfterLast(':')

                            val item =
                                embyApiFactory.create(serverUrl).getItemWithChapters(
                                    userId = userId,
                                    itemId = track.id.removePrefix("emby:"),
                                    accessToken = authToken,
                                )
                            item.toChapters(
                                track = track,
                                bookId = bookId,
                                downloaded = isAudiobookCached,
                            ).takeIf { it.isNotEmpty() }
                                ?: listOf(track.asChapter(0L, bookId))
                        }
                } catch (t: Throwable) {
                    Timber.e(t, "Failed to load Emby chapters for book $bookId, keeping existing chapters")
                    return
                }

            // Chapters are numbered per track; number them across the whole book so they sort in
            // playback order. Tracks were already ordered above, so the running index is monotonic.
            val numbered = chapters.mapIndexed { position, chapter -> chapter.copy(index = position + 1L) }

            Timber.i("Loaded ${numbered.size} Emby chapters for book $bookId")
            chapterDao.deleteByBookId(bookId)
            chapterDao.insertAll(numbered)
        }
    }
