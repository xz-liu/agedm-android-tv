package io.agedm.tv.ui

import android.widget.TextView
import androidx.core.view.isVisible
import io.agedm.tv.R
import io.agedm.tv.data.FirstEpisodeCheck
import io.agedm.tv.data.FirstEpisodeStatus
import kotlinx.coroutines.delay

internal suspend fun TextView.showFirstEpisodeCheck(check: FirstEpisodeCheck?) {
    val remaining = check?.remainingMs(System.currentTimeMillis()) ?: 0L
    val label = when (check?.status) {
        FirstEpisodeStatus.REACHABLE -> R.string.first_episode_reachable
        FirstEpisodeStatus.UNREACHABLE -> R.string.first_episode_unreachable
        else -> null
    }
    if (label != null && remaining > 0) {
        setText(label)
        setTextColor(if (check?.status == FirstEpisodeStatus.REACHABLE) 0xFF9DF3C8.toInt() else 0xFFFFBAAC.toInt())
        isVisible = true
        delay(remaining)
    }
    isVisible = false
}
