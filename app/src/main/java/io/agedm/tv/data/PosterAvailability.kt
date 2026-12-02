package io.agedm.tv.data

import android.database.sqlite.SQLiteException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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

/** Posters only read the cache. A foreground detail page may refresh its own title. */
internal class PosterAvailability(
    private val cache: ContentCache?,
    private val probe: suspend (AnimeDetail) -> FirstEpisodeStatus,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val lock = Mutex()

    suspend fun cached(id: Long): FirstEpisodeCheck? = withContext(Dispatchers.IO) { readFresh(id) }

    suspend fun check(detail: AnimeDetail): FirstEpisodeCheck? = withContext(Dispatchers.IO) {
        lock.withLock {
            readFresh(detail.animeId)?.let { return@withLock it }
            val status = try {
                withTimeoutOrNull(25_000L) { probe(detail) } ?: FirstEpisodeStatus.UNKNOWN
            } catch (_: ProbePaused) {
                return@withLock null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                FirstEpisodeStatus.UNKNOWN
            }
            save(detail.animeId, status)
        }
    }

    suspend fun recordPlayback(id: Long, status: FirstEpisodeStatus) = withContext(Dispatchers.IO) {
        lock.withLock { save(id, status) }
    }

    private fun key(id: Long) = "first_episode_v1_$id"

    private fun readFresh(id: Long): FirstEpisodeCheck? {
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
