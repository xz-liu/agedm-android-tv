package io.agedm.tv.data

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UriUtil
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import java.io.IOException
import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

private class MissingResource : IOException()
private const val PLAYLIST_LIMIT = 192 * 1024L
private const val SAMPLE_LIMIT = 2048L

/** Checks a fresh parser result, never sharing its signed media URL with the player. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class FirstEpisodeProbe(client: OkHttpClient, private val limit: ProbeRequestLimit = ProbeRequestLimit()) {
    private val client = client.newBuilder().retryOnConnectionFailure(false).addNetworkInterceptor(limit).build()

    suspend fun text(url: String, headers: Map<String, String>, limit: Long): String =
        get(url, headers) { response ->
            val bytes = response.peekBody(limit + 1).bytes()
            if (bytes.size > limit) throw IOException("Response too large")
            bytes.toString(Charsets.UTF_8)
        }

    suspend fun checkSources(
        parsers: List<String?>,
        resolve: suspend (String) -> String?,
        headers: (String) -> Map<String, String>,
    ): FirstEpisodeStatus {
        var uncertain = false
        for (parser in parsers.distinct()) {
            if (parser == null) {
                uncertain = true
                continue
            }
            try {
                val url = resolve(parser)
                if (url != null && checkMedia(url, headers(parser))) return FirstEpisodeStatus.REACHABLE
                uncertain = true // A dynamic parser or an unrecognized format needs the actual player.
            } catch (paused: ProbePaused) {
                throw paused
            } catch (_: MissingResource) {
                // A 404/410 on one route says nothing about the other routes.
            } catch (_: IOException) {
                uncertain = true
            } catch (_: IllegalArgumentException) {
                uncertain = true
            }
        }
        return if (uncertain) FirstEpisodeStatus.UNKNOWN else FirstEpisodeStatus.UNREACHABLE
    }

    private suspend fun checkMedia(
        url: String,
        headers: Map<String, String>,
        master: HlsMultivariantPlaylist? = null,
    ): Boolean {
        val (playlist, isMedia) = get(url, headers) { response ->
            val prefix = response.peekBody(SAMPLE_LIMIT).bytes()
            if (!prefix.toString(Charsets.UTF_8).trimStart('\uFEFF', ' ', '\n', '\r', '\t').startsWith("#EXTM3U")) {
                return@get null to hasMediaSignature(prefix)
            }
            val bytes = response.peekBody(PLAYLIST_LIMIT + 1).bytes()
            if (bytes.size > PLAYLIST_LIMIT) throw IOException("Playlist too large")
            val parser = master?.let { HlsPlaylistParser(it, null) } ?: HlsPlaylistParser()
            parser.parse(Uri.parse(response.request.url.toString()), bytes.inputStream()) to false
        }
        return when (playlist) {
            null -> isMedia
            is HlsMultivariantPlaylist -> {
                if (master != null) return false
                val variants = playlist.variants.distinctBy { it.url }
                var allMissing = variants.size in 1..2
                for (variant in variants.take(2)) {
                    try {
                        if (checkMedia(variant.url.toString(), headers, playlist)) return true
                        allMissing = false
                    } catch (paused: ProbePaused) {
                        throw paused
                    } catch (_: MissingResource) {
                        // Try the next rendition before declaring this route missing.
                    } catch (_: IOException) {
                        allMissing = false
                    }
                }
                if (allMissing) throw MissingResource()
                false
            }
            is HlsMediaPlaylist -> {
                val first = playlist.segments.firstOrNull() ?: return false
                if (first.hasGapTag || first.drmInitData != null) return false
                val init = first.initializationSegment
                (init == null || checkSegment(playlist.baseUri, init, headers)) &&
                    checkSegment(playlist.baseUri, first, headers)
            }
            else -> false
        }
    }

    private suspend fun checkSegment(base: String, segment: HlsMediaPlaylist.Segment, headers: Map<String, String>): Boolean {
        val offset = segment.byteRangeOffset
        val size = if (segment.byteRangeLength == C.LENGTH_UNSET.toLong()) SAMPLE_LIMIT else minOf(SAMPLE_LIMIT, segment.byteRangeLength)
        if (size <= 0) return false
        val requestHeaders = if (offset > 0 || segment.byteRangeLength != C.LENGTH_UNSET.toLong()) {
            headers + ("Range" to "bytes=$offset-${offset + size - 1}")
        } else headers
        val sample = get(UriUtil.resolve(base, segment.url), requestHeaders) { response ->
            if (offset > 0 && response.code != 206) return@get byteArrayOf()
            response.peekBody(size).bytes()
        }
        val keyUri = segment.fullSegmentEncryptionKeyUri ?: return hasMediaSignature(sample)
        if (sample.size < 16) return false
        val key = get(UriUtil.resolve(base, keyUri), headers) { it.peekBody(17).bytes() }
        val iv = segment.encryptionIV?.removePrefix("0x")?.removePrefix("0X")?.padStart(32, '0') ?: return false
        if (key.size != 16 || iv.length != 32) return false
        val ivBytes = iv.chunked(2).map { it.toIntOrNull(16)?.toByte() ?: return false }.toByteArray()
        return try {
            val cipher = Cipher.getInstance("AES/CBC/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(ivBytes))
            hasMediaSignature(cipher.doFinal(sample, 0, sample.size / 16 * 16))
        } catch (_: GeneralSecurityException) {
            false
        }
    }

    private suspend fun <T> get(url: String, headers: Map<String, String>, read: (Response) -> T): T =
        suspendCancellableCoroutine { continuation ->
            limit.ensureAllowed()
            val request = Request.Builder().url(url).apply { headers.forEach { (key, value) -> header(key, value) } }.build()
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(e)
                }
                override fun onResponse(call: Call, response: Response) {
                    try {
                        val value = response.use {
                            if (it.code == 404 || it.code == 410) throw MissingResource()
                            if (!it.isSuccessful) throw IOException("HTTP ${it.code}")
                            read(it)
                        }
                        if (continuation.isActive) continuation.resume(value)
                    } catch (e: Exception) {
                        if (continuation.isActive) continuation.resumeWithException(e)
                    }
                }
            })
        }
}

private fun hasMediaSignature(bytes: ByteArray): Boolean {
    if (bytes.size < 12) return false
    val box = String(bytes, 4, 4, Charsets.US_ASCII)
    if (box in setOf("ftyp", "styp", "moov", "moof", "sidx", "mdat")) return true
    if (bytes[0] == 0x1a.toByte() && bytes[1] == 0x45.toByte() && bytes[2] == 0xdf.toByte() && bytes[3] == 0xa3.toByte()) return true
    if (String(bytes, 0, 3, Charsets.US_ASCII) in setOf("FLV", "ID3")) return true
    // Some AGE HLS hosts put an image before the transport packets.
    return (0 until (bytes.size - 376)).any { i -> bytes[i] == 0x47.toByte() &&
        bytes[i + 188] == 0x47.toByte() && bytes[i + 376] == 0x47.toByte() }
}
