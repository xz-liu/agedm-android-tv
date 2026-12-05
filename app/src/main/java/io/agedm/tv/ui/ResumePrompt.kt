package io.agedm.tv.ui

import io.agedm.tv.data.AnimeDetail
import io.agedm.tv.data.EpisodeSource
import io.agedm.tv.data.PlaybackRecord

private const val THREE_MINUTES_MS = 180_000L
private val numberedEpisode = Regex(
    """(?:第\s*|EP(?:ISODE)?\.?\s*)?(\d+)(?:\s*[集话話回期].*)?""",
    RegexOption.IGNORE_CASE,
)

internal fun shouldOfferResume(
    record: PlaybackRecord,
    detail: AnimeDetail,
    latestSourceKey: String?,
    requestedEpisodeIndex: Int,
): Boolean {
    if (record.completed || record.positionMs < 30_000L) return false
    val recordedSource = detail.sources.firstOrNull { it.key == record.sourceKey } ?: return false
    if (recordedSource.episodes.none { it.index == record.episodeIndex }) return false

    if (latestSourceKey == null || detail.status.trim() != "连载") return true
    if (record.durationMs < record.positionMs || record.durationMs - record.positionMs >= THREE_MINUTES_MS) return true

    val source = detail.sources.firstOrNull { it.key == latestSourceKey } ?: return true
    return !source.latestFollows(record, requestedEpisodeIndex)
}

private fun EpisodeSource.latestFollows(record: PlaybackRecord, requestedEpisodeIndex: Int): Boolean {
    val latest = episodes.lastOrNull() ?: return false
    if (latest.index != requestedEpisodeIndex) return false
    if (key == record.sourceKey && latest.index == record.episodeIndex) return false

    // Playable lists can omit episodes, and different sources can number their list positions differently.
    fun number(label: String) = numberedEpisode.matchEntire(label.trim())?.groupValues?.get(1)?.toIntOrNull()
    val savedNumber = number(record.episodeLabel)
    val latestNumber = number(latest.label)
    if (savedNumber != null && latestNumber != null) return latestNumber - 1 == savedNumber

    val previous = episodes.getOrNull(episodes.lastIndex - 1) ?: return false
    return key == record.sourceKey && previous.index == record.episodeIndex &&
        latest.index - 1 == previous.index && previous.label == record.episodeLabel
}
