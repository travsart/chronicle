package local.oss.chronicle.data.sources.emby

import com.google.common.truth.Truth.assertThat
import local.oss.chronicle.data.model.MediaItemTrack
import org.junit.Test

class EmbyChaptersTest {
    // Emby reports positions in ticks: 10,000 ticks per millisecond
    private fun ms(millis: Long) = millis * 10_000L

    private val track =
        MediaItemTrack(
            id = "emby:123",
            libraryId = "emby:library:abc",
            title = "Whole Book",
            discNumber = 1,
            index = 1,
            duration = 95_053_392L,
        )

    @Test
    fun `maps real m4b chapters from ticks to millisecond offsets`() {
        // Taken from an ffprobe dump of a real 112-chapter file (start values in ms)
        val item =
            EmbyItem(
                id = "123",
                name = "Whole Book",
                runTimeTicks = ms(95_053_392L),
                chapters =
                    listOf(
                        EmbyChapter(name = "Opening Credits", startPositionTicks = ms(0L)),
                        EmbyChapter(name = "Chapter 1", startPositionTicks = ms(31_973L)),
                        EmbyChapter(name = "Chapter 2", startPositionTicks = ms(1_579_815L)),
                        EmbyChapter(name = "Epilogue", startPositionTicks = ms(94_413_464L)),
                        EmbyChapter(name = "End Credits", startPositionTicks = ms(94_999_883L)),
                    ),
            )

        val chapters = item.toChapters(track, bookId = "emby:album", downloaded = false)

        assertThat(chapters.map { it.title })
            .containsExactly("Opening Credits", "Chapter 1", "Chapter 2", "Epilogue", "End Credits")
            .inOrder()
        assertThat(chapters.map { it.startTimeOffset })
            .containsExactly(0L, 31_973L, 1_579_815L, 94_413_464L, 94_999_883L)
            .inOrder()
        // Each chapter ends where the next begins; the last runs to the end of the track
        assertThat(chapters.map { it.endTimeOffset })
            .containsExactly(31_973L, 1_579_815L, 94_413_464L, 94_999_883L, 95_053_392L)
            .inOrder()
        assertThat(chapters.map { it.index }).containsExactly(1L, 2L, 3L, 4L, 5L).inOrder()
        assertThat(chapters.all { it.trackId == "emby:123" && it.bookId == "emby:album" }).isTrue()
    }

    @Test
    fun `sorts chapters that arrive out of order`() {
        val item =
            EmbyItem(
                id = "123",
                name = "Whole Book",
                chapters =
                    listOf(
                        EmbyChapter(name = "Second", startPositionTicks = ms(60_000L)),
                        EmbyChapter(name = "First", startPositionTicks = ms(0L)),
                    ),
            )

        val chapters = item.toChapters(track, bookId = "emby:album", downloaded = false)

        assertThat(chapters.map { it.title }).containsExactly("First", "Second").inOrder()
        assertThat(chapters.first().endTimeOffset).isEqualTo(60_000L)
    }

    @Test
    fun `falls back to chapters reported on the media source`() {
        val item =
            EmbyItem(
                id = "123",
                name = "Whole Book",
                mediaSources =
                    listOf(
                        EmbyMediaSource(chapters = null),
                        EmbyMediaSource(
                            chapters =
                                listOf(
                                    EmbyChapter(name = "A", startPositionTicks = ms(0L)),
                                    EmbyChapter(name = "B", startPositionTicks = ms(10_000L)),
                                ),
                        ),
                    ),
            )

        val chapters = item.toChapters(track, bookId = "emby:album", downloaded = false)

        assertThat(chapters.map { it.title }).containsExactly("A", "B").inOrder()
    }

    @Test
    fun `ignores intro and credits markers`() {
        val item =
            EmbyItem(
                id = "123",
                name = "Whole Book",
                chapters =
                    listOf(
                        EmbyChapter(name = "Chapter 1", startPositionTicks = ms(0L), markerType = "Chapter"),
                        EmbyChapter(name = "Intro", startPositionTicks = ms(5_000L), markerType = "IntroStart"),
                        EmbyChapter(name = "Credits", startPositionTicks = ms(90_000L), markerType = "CreditsStart"),
                    ),
            )

        val chapters = item.toChapters(track, bookId = "emby:album", downloaded = false)

        assertThat(chapters.map { it.title }).containsExactly("Chapter 1")
        assertThat(chapters.single().endTimeOffset).isEqualTo(95_053_392L)
    }

    @Test
    fun `names unnamed chapters by position`() {
        val item =
            EmbyItem(
                id = "123",
                name = "Whole Book",
                chapters =
                    listOf(
                        EmbyChapter(name = null, startPositionTicks = ms(0L)),
                        EmbyChapter(name = "  ", startPositionTicks = ms(1_000L)),
                    ),
            )

        val chapters = item.toChapters(track, bookId = "emby:album", downloaded = false)

        assertThat(chapters.map { it.title }).containsExactly("Chapter 1", "Chapter 2").inOrder()
    }

    @Test
    fun `drops duplicate start positions so no chapter has zero length`() {
        val item =
            EmbyItem(
                id = "123",
                name = "Whole Book",
                chapters =
                    listOf(
                        EmbyChapter(name = "A", startPositionTicks = ms(0L)),
                        EmbyChapter(name = "A again", startPositionTicks = ms(0L)),
                        EmbyChapter(name = "B", startPositionTicks = ms(1_000L)),
                    ),
            )

        val chapters = item.toChapters(track, bookId = "emby:album", downloaded = false)

        assertThat(chapters.map { it.title }).containsExactly("A", "B").inOrder()
    }

    @Test
    fun `returns empty when Emby reports no chapters`() {
        val item = EmbyItem(id = "123", name = "Whole Book")

        assertThat(item.toChapters(track, bookId = "emby:album", downloaded = false)).isEmpty()
        assertThat(
            item.copy(chapters = emptyList()).toChapters(track, bookId = "emby:album", downloaded = false),
        ).isEmpty()
    }

    @Test
    fun `uses item runtime when the track has no duration`() {
        val item =
            EmbyItem(
                id = "123",
                name = "Whole Book",
                runTimeTicks = ms(50_000L),
                chapters = listOf(EmbyChapter(name = "Only", startPositionTicks = ms(0L))),
            )

        val chapters =
            item.toChapters(track.copy(duration = 0L), bookId = "emby:album", downloaded = false)

        assertThat(chapters.single().endTimeOffset).isEqualTo(50_000L)
    }

    @Test
    fun `chapter ids are unique across tracks and positions`() {
        fun chaptersFor(trackId: String): List<Long> =
            EmbyItem(
                id = trackId,
                name = "Part",
                chapters =
                    listOf(
                        EmbyChapter(name = "One", startPositionTicks = ms(0L)),
                        EmbyChapter(name = "Two", startPositionTicks = ms(1_000L)),
                    ),
            ).toChapters(track.copy(id = "emby:$trackId"), bookId = "emby:album", downloaded = false)
                .map { it.id }

        val ids = chaptersFor("1") + chaptersFor("2")

        assertThat(ids).containsNoDuplicates()
    }

    @Test
    fun `carries downloaded flag and disc number`() {
        val item =
            EmbyItem(
                id = "123",
                name = "Whole Book",
                chapters = listOf(EmbyChapter(name = "One", startPositionTicks = ms(0L))),
            )

        val chapter =
            item.toChapters(track.copy(discNumber = 2), bookId = "emby:album", downloaded = true).single()

        assertThat(chapter.downloaded).isTrue()
        assertThat(chapter.discNumber).isEqualTo(2)
    }
}
