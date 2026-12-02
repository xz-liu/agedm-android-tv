package io.agedm.tv.data

import android.database.sqlite.SQLiteException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal enum class FirstEpisodeStatus(val ttlMs: Long) {
    REACHABLE(30 * 60_000L),
    UNREACHABLE(5 * 60_000L),
    UNKNOWN(2 * 60_000L),
}

@Serializable
internal data class FirstEpisodeCheck(val status: FirstEpisodeStatus, val checkedAt: Long) {
    fun remainingMs(now: Long): Long {
        val age = now - checkedAt
        return if (age in 0 until status.ttlMs) status.ttlMs - age else 0
    }
}

/** All poster rows share a browsing lane and a second slot for the focused poster. */
internal class PosterAvailability(
    private val cache: ContentCache?,
    private val probe: suspend (Long) -> FirstEpisodeStatus,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val background = Semaphore(1)
    private val slots = Semaphore(2)
    private class PendingTitle(val mutex: Mutex = Mutex(), var callers: Int = 0)
    private val pending = mutableMapOf<Long, PendingTitle>()

    suspend fun check(id: Long, focused: Boolean): FirstEpisodeCheck = withContext(Dispatchers.IO) {
        cached(id)?.let { return@withContext it }
        if (focused) refresh(id) else background.withPermit { refresh(id) }
    }

    private suspend fun refresh(id: Long): FirstEpisodeCheck = withTitleLock(id) {
        cached(id) ?: slots.withPermit {
            val status = try {
                withTimeoutOrNull(25_000L) { probe(id) } ?: FirstEpisodeStatus.UNKNOWN
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                FirstEpisodeStatus.UNKNOWN
            }
            save(id, status)
        }
    }

    suspend fun recordPlayback(id: Long, status: FirstEpisodeStatus) = withContext(Dispatchers.IO) {
        withTitleLock(id) { save(id, status) }
    }

    private suspend fun <T> withTitleLock(id: Long, work: suspend () -> T): T {
        val title = synchronized(pending) { pending.getOrPut(id) { PendingTitle() }.also { it.callers++ } }
        try {
            return title.mutex.withLock { work() }
        } finally {
            synchronized(pending) { if (--title.callers == 0) pending.remove(id) }
        }
    }

    private fun key(id: Long) = "first_episode_v1_$id"

    private fun cached(id: Long): FirstEpisodeCheck? {
        val raw = try { cache?.peek(key(id)) } catch (_: SQLiteException) { null } ?: return null
        return runCatching { Json.decodeFromString<FirstEpisodeCheck>(raw) }.getOrNull()
            ?.takeIf { it.remainingMs(now()) > 0L }
    }

    private fun save(id: Long, status: FirstEpisodeStatus): FirstEpisodeCheck {
        val result = FirstEpisodeCheck(status, now())
        try {
            cache?.put(key(id), Json.encodeToString(result))
        } catch (_: SQLiteException) {
            // A full disk must not stop playback or prevent showing this check.
        }
        return result
    }
}
