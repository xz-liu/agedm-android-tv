package io.agedm.tv.ui

import io.agedm.tv.data.AnimeDetail
import io.agedm.tv.data.EpisodeItem
import io.agedm.tv.data.EpisodeSource
import io.agedm.tv.data.PlaybackRecord
import io.agedm.tv.data.PlayerJx
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ResumePromptTest {
    private val source = EpisodeSource("a", "AGE", false, listOf(
        EpisodeItem(0, "第09集", "9"), EpisodeItem(1, "第10集", "10"), EpisodeItem(2, "第11集", "11"),
    ))
    private val detail = AnimeDetail(7, "动画", "", "", "连载", "", sources = listOf(source),
        related = emptyList(), similar = emptyList(), vipSourceKeys = emptySet(), playerJx = PlayerJx())
    private val record = PlaybackRecord(7, "动画", "", "a", "AGE", 1, "第10集",
        positionMs = 1_260_001L, durationMs = 1_440_000L, lastUpdatedEpochMs = 1L)

    @Test fun skipsOnlyBelowThreeMinutes() {
        assertFalse(shouldOfferResume(record, detail, "a", 2))
        assertTrue(shouldOfferResume(record.copy(positionMs = 1_260_000), detail, "a", 2))
        assertTrue(shouldOfferResume(record.copy(positionMs = 1_259_999), detail, "a", 2))
    }

    @Test fun normalSelectionFinishedSeriesAndStaleLatestSelectionKeepPrompt() {
        assertTrue(shouldOfferResume(record, detail, null, 2))
        assertTrue(shouldOfferResume(record, detail.copy(status = "完结"), "a", 2))
        assertTrue(shouldOfferResume(record, detail, "a", 1))
    }

    @Test fun savedLatestOrOlderEpisodeKeepsPrompt() {
        assertTrue(shouldOfferResume(record.copy(episodeIndex = 2, episodeLabel = "第11集"), detail, "a", 2))
        assertTrue(shouldOfferResume(record.copy(episodeIndex = 0, episodeLabel = "第09集"), detail, "a", 2))
    }

    @Test fun unknownOrInconsistentDurationKeepsPrompt() {
        assertTrue(shouldOfferResume(record.copy(durationMs = 0), detail, "a", 2))
        assertTrue(shouldOfferResume(record.copy(durationMs = record.positionMs - 1), detail, "a", 2))
    }

    @Test fun matchesEpisodeNumbersAcrossSourcesAndDetectsMissingEpisodes() {
        val other = source.copy(key = "b", episodes = listOf(EpisodeItem(0, "EP.11", "11")))
        assertFalse(shouldOfferResume(record, detail.copy(sources = listOf(source, other)), "b", 0))
        val gap = source.copy(episodes = source.episodes.take(2) + EpisodeItem(2, "第12话", "12"))
        assertTrue(shouldOfferResume(record, detail.copy(sources = listOf(gap)), "a", 2))
    }

    @Test fun titledEpisodesUseAdjacentPositionsOnSameSource() {
        val titled = source.copy(episodes = listOf(EpisodeItem(1, "归来", "10"), EpisodeItem(2, "相逢", "11")))
        val saved = record.copy(episodeLabel = "归来")
        assertFalse(shouldOfferResume(saved, detail.copy(sources = listOf(titled)), "a", 2))
        val other = titled.copy(key = "b")
        assertTrue(shouldOfferResume(saved, detail.copy(sources = listOf(titled, other)), "b", 2))
    }

    @Test fun completedShortAndMissingRecordsStillBypassPrompt() {
        assertFalse(shouldOfferResume(record.copy(completed = true), detail, null, 2))
        assertFalse(shouldOfferResume(record.copy(positionMs = 29_999), detail, null, 2))
        assertFalse(shouldOfferResume(record.copy(episodeIndex = 99), detail, null, 2))
    }
}
