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
import org.junit.Before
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

    @Before fun clearFixtureCache() = cache.clearAll()

    private fun detail(id: Long) = AnimeDetail(id, "title", "", "", "", "", sources = emptyList(),
        related = emptyList(), similar = emptyList(), vipSourceKeys = emptySet(), playerJx = PlayerJx())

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
        val lookup: suspend (AnimeDetail) -> FirstEpisodeStatus = {
            if (calls.incrementAndGet() == 1) FirstEpisodeStatus.UNREACHABLE else FirstEpisodeStatus.REACHABLE
        }
        val first = PosterAvailability(cache, lookup) { now }
        assertEquals(FirstEpisodeStatus.UNREACHABLE, first.check(detail(11))?.status)
        val reopened = PosterAvailability(cache, lookup) { now }
        now += FirstEpisodeStatus.UNREACHABLE.ttlMs - 1
        assertEquals(FirstEpisodeStatus.UNREACHABLE, reopened.check(detail(11))?.status)
        assertEquals(1, calls.get())
        now++
        assertEquals(FirstEpisodeStatus.REACHABLE, reopened.check(detail(11))?.status)
        assertEquals(2, calls.get())
        reopened.recordPlayback(11, FirstEpisodeStatus.UNKNOWN)
        assertEquals(FirstEpisodeStatus.UNKNOWN, reopened.check(detail(11))?.status)
        reopened.recordPlayback(11, FirstEpisodeStatus.REACHABLE)
        assertEquals(FirstEpisodeStatus.REACHABLE, reopened.check(detail(11))?.status)
        assertEquals(2, calls.get())
    }

    @Test fun cachedPosterReadsNeverStartOrWaitForADetailCheck() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val checks = PosterAvailability(cache, {
            if (calls.incrementAndGet() == 1) {
                started.complete(Unit)
                CompletableDeferred<Unit>().await()
            }
            FirstEpisodeStatus.REACHABLE
        })
        repeat(100) { assertNull(checks.cached(it.toLong())) }
        assertEquals(0, calls.get())
        val background = async { checks.check(detail(7)) }
        withTimeout(4000) { started.await() }
        assertNull(withTimeout(4000) { checks.cached(7) })
        background.cancelAndJoin()
        assertNull(checks.cached(7))
        assertEquals(FirstEpisodeStatus.REACHABLE, checks.check(detail(7))?.status)
        assertEquals(2, calls.get())
    }

    @Test fun repeatedDetailRequestsForOneTitleShareTheResult() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val checks = PosterAvailability(cache, {
            calls.incrementAndGet()
            started.complete(Unit)
            release.await()
            FirstEpisodeStatus.REACHABLE
        })
        val first = async { checks.check(detail(15)) }
        withTimeout(4000) { started.await() }
        val duplicate = async { checks.check(detail(15)) }
        release.complete(Unit)
        assertEquals(first.await(), duplicate.await())
        assertEquals(1, calls.get())
    }

    @Test fun openingADetailUsesItsLoadedLinesAndReturningToTheListOnlyReadsTheResult() = runBlocking {
        MockWebServer().use { server ->
            val parserBase = server.url("/parser/").toString()
            val media = server.url("/video.mp4")
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                check(chain.request().url.port == media.port) { "Unexpected extra detail or provider request" }
                chain.proceed(chain.request())
            }.build()
            val repo = AgeRepository(cache = cache, client = client)
            val episode = EpisodeItem(0, "第01集", "first")
            val loaded = detail(31).copy(
                sources = listOf(EpisodeSource("line", "站内", false, listOf(episode))),
                playerJx = PlayerJx(direct = parserBase),
            )
            server.enqueue(MockResponse().setBody("var Vurl = '$media';"))
            server.enqueue(MockResponse().setBody(Buffer().write(byteArrayOf(0, 0, 0, 24) + "ftypisom".toByteArray())))
            assertNull(repo.posterAvailability.cached(31))
            assertEquals(0, server.requestCount)
            val checked = repo.posterAvailability.check(loaded)
            assertEquals(FirstEpisodeStatus.REACHABLE, checked?.status)
            assertEquals("/parser/first", server.takeRequest().path)
            assertEquals("/video.mp4", server.takeRequest().path)
            assertEquals(checked, repo.posterAvailability.cached(31))
            assertEquals(checked, repo.posterAvailability.check(loaded))
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun rateLimitDuringVariantStopsAllChecksAndSurvivesReopening() = runBlocking {
        MockWebServer().use { server ->
            var time = 1_000_000L
            val client = OkHttpClient()
            fun checker() = FirstEpisodeProbe(client, ProbeRequestLimit(cache, { time }, { time }))
            var active = checker()
            val availability = PosterAvailability(cache, {
                active.checkSources(listOf("one", "two"), { server.url("/$it").toString() }, { emptyMap() })
            }) { time }
            server.enqueue(MockResponse().setBody("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1200\na\n#EXT-X-STREAM-INF:BANDWIDTH=900\nb\n"))
            server.enqueue(MockResponse().setResponseCode(429).addHeader("Retry-After", "900"))
            server.enqueue(MockResponse().setBody(okio.Buffer().write(byteArrayOf(0, 0, 0, 24) + "ftypisom".toByteArray())))
            assertNull(availability.check(detail(7)))
            assertNull(availability.cached(7))
            assertEquals(2, server.requestCount)
            active = checker()
            time += 899_999L
            assertNull(availability.check(detail(8)))
            assertEquals(2, server.requestCount)
            time++
            assertEquals(FirstEpisodeStatus.REACHABLE, availability.check(detail(7))?.status)
            assertEquals(3, server.requestCount)
        }
    }

    @Test fun requestBudgetCountsRedirectsAndIsSharedAcrossTitles() = runBlocking {
        MockWebServer().use { server ->
            var elapsed = 60_000L
            val active = FirstEpisodeProbe(OkHttpClient(), ProbeRequestLimit(elapsed = { elapsed }))
            repeat(16) { server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "/next$it")) }
            server.enqueue(MockResponse().setBody("ok"))
            suspend fun read() = active.text(server.url("/test").toString(), emptyMap(), 100)
            try { read(); fail("Expected the probe limit") } catch (_: ProbePaused) { }
            assertEquals(16, server.requestCount)
            elapsed += 59_999L
            try { read(); fail("Window still active") } catch (_: ProbePaused) { }
            assertEquals(16, server.requestCount)
            elapsed++
            assertEquals("ok", read())
        }
    }

    @Test fun retryDateAndMissingHeaderPauseOnlyAutomaticProbes() = runBlocking {
        for ((header, wait) in listOf("Thu, 01 Jan 1970 01:00:00 GMT" to 3_600_000L, null to 300_000L)) {
            MockWebServer().use { server ->
                var time = 0L
                val client = OkHttpClient()
                val active = FirstEpisodeProbe(client, ProbeRequestLimit(now = { time }))
                server.enqueue(MockResponse().setResponseCode(503).apply {
                    if (header != null) addHeader("Retry-After", header)
                })
                server.enqueue(MockResponse().setBody("player"))
                server.enqueue(MockResponse().setBody("probe"))
                val url = server.url("/episode")
                suspend fun read() = active.text(url.toString(), emptyMap(), 100)
                try { read(); fail("Expected cooldown") } catch (_: ProbePaused) { }
                time = wait - 1
                try { read(); fail("Cooldown should survive other requests") } catch (_: ProbePaused) { }
                client.newCall(okhttp3.Request.Builder().url(url).build()).execute().use {
                    assertEquals("player", it.body?.string())
                }
                time++
                assertEquals("probe", read())
            }
        }
    }

    @Test fun firstRegularEpisodeIsChosenEvenInReverseOrder() {
        val list = listOf("PV", "第02集", "第01集").mapIndexed { i, label -> EpisodeItem(i, label, "token") }
        assertEquals("第01集", list.firstEpisodeForCheck()?.label)
        assertNull(list.take(2).firstEpisodeForCheck())
        assertEquals("正片", listOf(EpisodeItem(0, "正片", "film")).firstEpisodeForCheck()?.label)
    }
}
