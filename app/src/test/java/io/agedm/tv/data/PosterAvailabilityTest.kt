package io.agedm.tv.data

import android.app.Application
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class PosterAvailabilityTest {
    private val cache get() = ContentCache(AppStorageDatabase.get(RuntimeEnvironment.getApplication()))
    private val probe = FirstEpisodeProbe(OkHttpClient())

    private fun playlist(tags: String = "") =
        "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:2\n${tags}#EXTINF:2,\nmedia\n#EXT-X-ENDLIST\n"

    @Test fun falsePositivesAndPartialFailureStayDistinct() = runBlocking {
        MockWebServer().use { server ->
            val url = server.url("/show.m3u8").toString()
            suspend fun check() = probe.checkSources(listOf("parser"), { url }, { emptyMap() })
            server.enqueue(MockResponse().setBody(playlist()))
            server.enqueue(MockResponse().setResponseCode(410))
            assertEquals(FirstEpisodeStatus.UNREACHABLE, check())
            server.enqueue(MockResponse().setBody(playlist()))
            server.enqueue(MockResponse().setBody("error: expired"))
            assertEquals(FirstEpisodeStatus.UNKNOWN, check())
            server.enqueue(MockResponse().setResponseCode(429))
            assertEquals(FirstEpisodeStatus.UNKNOWN, check())
            assertEquals(FirstEpisodeStatus.UNKNOWN, probe.checkSources(listOf("js"), { null }, { emptyMap() }))
            assertEquals(FirstEpisodeStatus.UNREACHABLE, probe.checkSources(emptyList(), { null }, { emptyMap() }))
        }
    }

    @Test fun otherRouteCanConfirmEncryptedFirstSegmentThroughRedirect() = runBlocking {
        MockWebServer().use { server ->
            val sample = javaClass.getResourceAsStream("/media/sample.ts")!!.use { it.readBytes() }
            val key = ByteArray(16) { it.toByte() }
            val encrypted = Cipher.getInstance("AES/CBC/PKCS5Padding").run {
                init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(ByteArray(16)))
                doFinal(sample)
            }
            server.enqueue(MockResponse().setResponseCode(404))
            server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "/cdn/master"))
            server.enqueue(MockResponse().setBody("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=900000\nfirst\n#EXT-X-STREAM-INF:BANDWIDTH=300000\nsecond\n"))
            server.enqueue(MockResponse().setResponseCode(410))
            server.enqueue(MockResponse().setBody(playlist("#EXT-X-KEY:METHOD=AES-128,URI=\"key\"\n")))
            server.enqueue(MockResponse().setBody(Buffer().write(encrypted)))
            server.enqueue(MockResponse().setBody(Buffer().write(key)))
            val status = probe.checkSources(listOf("a", "b"), { server.url("/$it").toString() }, { mapOf("Referer" to "https://example.org/player") })
            assertEquals(FirstEpisodeStatus.REACHABLE, status)
            for (path in listOf("/a", "/b", "/cdn/master", "/cdn/first", "/cdn/second", "/cdn/media", "/cdn/key")) {
                val req = server.takeRequest()
                assertEquals(path, req.path)
                assertEquals("https://example.org/player", req.getHeader("Referer"))
            }
        }
    }

    @Test fun negativeCacheExpiresAndPlaybackCanImmediatelyCorrectIt() = runBlocking {
        var now = 500L
        val calls = AtomicInteger()
        val lookup: suspend (Long) -> FirstEpisodeStatus = {
            if (calls.incrementAndGet() == 1) FirstEpisodeStatus.UNREACHABLE else FirstEpisodeStatus.REACHABLE
        }
        val first = PosterAvailability(cache, lookup) { now }
        assertEquals(FirstEpisodeStatus.UNREACHABLE, first.check(11, false).status)
        val reopened = PosterAvailability(cache, lookup) { now }
        now += FirstEpisodeStatus.UNREACHABLE.ttlMs - 1
        assertEquals(FirstEpisodeStatus.UNREACHABLE, reopened.check(11, true).status)
        assertEquals(1, calls.get())
        now++
        assertEquals(FirstEpisodeStatus.REACHABLE, reopened.check(11, true).status)
        assertEquals(2, calls.get())
        reopened.recordPlayback(11, FirstEpisodeStatus.UNKNOWN)
        assertEquals(FirstEpisodeStatus.UNKNOWN, reopened.check(11, false).status)
        reopened.recordPlayback(11, FirstEpisodeStatus.REACHABLE)
        assertEquals(FirstEpisodeStatus.REACHABLE, reopened.check(11, false).status)
        assertEquals(2, calls.get())
    }

    @Test fun focusHasCapacityAndCancellingDoesNotCacheFailure() = runBlocking {
        val firstStarted = CompletableDeferred<Unit>()
        val finishFirst = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val checks = PosterAvailability(cache, { id ->
            if (id == 7L && calls.incrementAndGet() == 1) {
                firstStarted.complete(Unit)
                finishFirst.await()
            }
            FirstEpisodeStatus.REACHABLE
        })
        val background = async { checks.check(7, false) }
        withTimeout(4000) { firstStarted.await() }
        val duplicate = async { checks.check(7, false) }
        assertEquals(FirstEpisodeStatus.REACHABLE, withTimeout(4000) { checks.check(8, true) }.status)
        background.cancelAndJoin()
        assertEquals(FirstEpisodeStatus.REACHABLE, withTimeout(4000) { duplicate.await() }.status)
        assertEquals(2, calls.get())
    }

    @Test fun simultaneousPostersForOneTitleShareTheResult() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val checks = PosterAvailability(cache, {
            calls.incrementAndGet()
            started.complete(Unit)
            release.await()
            FirstEpisodeStatus.REACHABLE
        })
        val first = async { checks.check(15, false) }
        withTimeout(4000) { started.await() }
        val duplicate = async { checks.check(15, true) }
        release.complete(Unit)
        assertEquals(first.await(), duplicate.await())
        assertEquals(1, calls.get())
    }

    @Test fun firstRegularEpisodeIsChosenEvenInReverseOrder() {
        val list = listOf("PV", "第02集", "第01集").mapIndexed { i, label -> EpisodeItem(i, label, "token") }
        assertEquals("第01集", list.firstEpisodeForCheck()?.label)
        assertNull(list.take(2).firstEpisodeForCheck())
        assertEquals("正片", listOf(EpisodeItem(0, "正片", "film")).firstEpisodeForCheck()?.label)
    }
}
