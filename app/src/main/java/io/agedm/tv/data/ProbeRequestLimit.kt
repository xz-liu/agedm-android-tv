package io.agedm.tv.data

import android.database.sqlite.SQLiteException
import android.os.SystemClock
import java.io.IOException
import okhttp3.Interceptor
import okhttp3.Response

internal class ProbePaused : IOException()

/** Installed on the automatic probe client only. Count each exchange, including redirects. */
internal class ProbeRequestLimit(
    private val cache: ContentCache? = null,
    private val now: () -> Long = System::currentTimeMillis,
    private val elapsed: () -> Long = SystemClock::elapsedRealtime,
) : Interceptor {
    private val attempts = ArrayDeque<Long>()
    private var resumeAt: Long? = null

    @Synchronized
    fun ensureAllowed() {
        val until = resumeAt ?: try {
            cache?.peek(COOLDOWN_KEY)?.toLongOrNull() ?: 0L
        } catch (_: SQLiteException) {
            0L
        }.also { resumeAt = it }
        if (now() < until) throw ProbePaused()
        val cutoff = elapsed() - 60_000L
        while (attempts.isNotEmpty() && attempts.first() <= cutoff) attempts.removeFirst()
        if (attempts.size >= 16) throw ProbePaused()
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        synchronized(this) {
            ensureAllowed()
            attempts.addLast(elapsed())
        }
        val response = chain.proceed(chain.request())
        if (response.code == 429 || response.code == 503) {
            response.use { pauseAfter(it) }
            throw ProbePaused()
        }
        return response
    }

    @Synchronized
    private fun pauseAfter(response: Response) {
        val time = now()
        val seconds = response.header("Retry-After")?.trim()?.toLongOrNull()?.takeIf { it >= 0 }
        val requested = if (seconds != null) {
            time + seconds.coerceAtMost((Long.MAX_VALUE - time) / 1000) * 1000
        } else response.headers.getDate("Retry-After")?.time ?: 0L
        val until = maxOf(resumeAt ?: 0L, time + 5 * 60_000L, requested)
        resumeAt = until
        try {
            cache?.put(COOLDOWN_KEY, until.toString())
        } catch (_: SQLiteException) {
            // The in-memory deadline still applies if the cache cannot be written.
        }
    }

    private companion object { const val COOLDOWN_KEY = "first_episode_retry_after" }
}
