package io.agedm.tv.data

/** UI, history and player selections all use positions in the playable list. */
internal fun parsePlaylistEpisodes(rows: List<List<String>>): List<EpisodeItem> =
    rows.mapIndexedNotNull { originalIndex, row ->
        val token = row.getOrNull(1)?.trim().orEmpty()
        if (token.isEmpty()) null else EpisodeItem(
            index = originalIndex,
            label = row.getOrNull(0)?.trim().orEmpty().ifBlank { "第${originalIndex + 1}集" },
            token = token,
        )
    }.mapIndexed { position, episode -> episode.copy(index = position) }

private val firstEpisodeLabel = Regex("""^(?:(?:第|EP(?:ISODE)?)\s*)?(?:0*1|一)(?:\s*[集话話回期](?:\D.*)?|$)""", RegexOption.IGNORE_CASE)
private val standaloneLabels = setOf("全集", "正片", "完整版", "剧场版", "HD", "BD", "全一话")

internal fun List<EpisodeItem>.firstEpisodeForCheck(): EpisodeItem? =
    firstOrNull { firstEpisodeLabel.matches(it.label.trim()) }
        ?: singleOrNull()?.takeIf { it.label.trim() in standaloneLabels }
