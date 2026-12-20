package com.autocast.player.core

import android.net.Uri
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.AudioTrackType
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamType
import org.schabi.newpipe.extractor.stream.VideoStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

object YouTubeStreamExtractor {

    private const val TAG = "YouTubeExtractor"
    private const val TIMEOUT_MS = 18_000L
    private const val HTTP_CONNECT_TIMEOUT_MS = 15_000
    private const val HTTP_READ_TIMEOUT_MS = 15_000
    private const val DEFAULT_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val HEIGHT_REGEX = Regex("(\\d{3,4})p", RegexOption.IGNORE_CASE)

    @Volatile
    private var initialized = false
    private val initLock = Any()

    data class VideoOption(
        val url: String,
        val height: Int,
        val isVideoOnly: Boolean,
        val fps: Int,
        val codecScore: Int
    )

    data class ExtractedYouTubeMedia(
        val originalUrl: String,
        val title: String,
        val isLive: Boolean,
        val hlsUrl: String?,
        val videoOptions: List<VideoOption>,
        val muxedOptions: List<VideoOption>,
        val audioUrl: String?,
        val originalAudioLanguage: String?
    )

    private fun ensureInitialized() {
        if (initialized) return
        synchronized(initLock) {
            if (!initialized) {
                NewPipe.init(HttpUrlConnectionDownloader)
                initialized = true
            }
        }
    }

    suspend fun extract(rawUrl: String): ExtractedYouTubeMedia? {
        return withContext(Dispatchers.IO) {
            withTimeoutOrNull(TIMEOUT_MS) {
                try {
                    ensureInitialized()
                    val canonicalUrl = canonicalizeYouTubeUrl(rawUrl)
                    val info = StreamInfo.getInfo(ServiceList.YouTube, canonicalUrl)

                    val isLive = info.streamType == StreamType.LIVE_STREAM ||
                        info.streamType == StreamType.AUDIO_LIVE_STREAM
                    val hlsUrl = info.hlsUrl?.takeIf { it.isNotBlank() }

                    val deviceLang = Locale.getDefault().language.lowercase(Locale.US)
                    val bestAudio = info.audioStreams
                        .filter { !it.content.isNullOrBlank() }
                        .sortedWith(
                            compareByDescending<AudioStream> {
                                when (it.audioTrackType) {
                                    AudioTrackType.ORIGINAL -> 3
                                    null -> 2
                                    AudioTrackType.DUBBED -> 1
                                    AudioTrackType.DESCRIPTIVE, AudioTrackType.SECONDARY -> 0
                                }
                            }.thenByDescending {
                                val lang = it.audioLocale?.language?.lowercase(Locale.US).orEmpty()
                                if (lang.isNotEmpty() && lang == deviceLang) 1 else 0
                            }.thenByDescending {
                                when (it.format) {
                                    MediaFormat.M4A -> 2
                                    MediaFormat.WEBMA, MediaFormat.WEBMA_OPUS -> 1
                                    else -> 0
                                }
                            }.thenByDescending { it.averageBitrate }
                        )
                        .firstOrNull()
                    val bestAudioUrl = bestAudio?.content
                    val originalAudioLang = info.audioStreams
                        .firstOrNull { it.audioTrackType == AudioTrackType.ORIGINAL }
                        ?.audioLocale?.language?.takeIf { it.isNotBlank() }
                        ?: bestAudio?.audioLocale?.language?.takeIf { it.isNotBlank() }

                    val videoOptions = buildVideoOptions(info, bestAudioUrl)
                    val muxedOptions = buildMuxedOptions(info)

                    Log.i(
                        TAG,
                        "Extracted '${info.name}' (live=$isLive, hls=${hlsUrl != null}, " +
                            "videos=${videoOptions.size}, muxed=${muxedOptions.size}, " +
                            "audio=${bestAudioUrl != null} " +
                            "[type=${bestAudio?.audioTrackType}, locale=${bestAudio?.audioLocale?.language}, " +
                            "origLang=$originalAudioLang, fmt=${bestAudio?.format}, br=${bestAudio?.averageBitrate}])"
                    )

                    ExtractedYouTubeMedia(
                        originalUrl = rawUrl,
                        title = info.name.orEmpty(),
                        isLive = isLive,
                        hlsUrl = hlsUrl,
                        videoOptions = videoOptions,
                        muxedOptions = muxedOptions,
                        audioUrl = bestAudioUrl,
                        originalAudioLanguage = originalAudioLang
                    )
                } catch (t: Throwable) {
                    Log.w(TAG, "Extraction failed for $rawUrl: ${t.javaClass.simpleName}: ${t.message}")
                    null
                }
            }
        }
    }

    private fun canonicalizeYouTubeUrl(rawUrl: String): String {
        val uri = runCatching { Uri.parse(rawUrl) }.getOrNull() ?: return rawUrl
        val host = uri.host.orEmpty().lowercase(Locale.US)
        if (host == "m.youtube.com" || host == "music.youtube.com" || host == "youtube.com") {
            return uri.buildUpon().authority("www.youtube.com").build().toString()
        }
        return rawUrl
    }

    private fun buildVideoOptions(info: StreamInfo, bestAudioUrl: String?): List<VideoOption> {
        val candidates = mutableListOf<VideoOption>()

        if (!bestAudioUrl.isNullOrBlank()) {
            info.videoOnlyStreams.forEach { stream ->
                toVideoOption(stream, isVideoOnly = true)?.let { candidates.add(it) }
            }
        }
        info.videoStreams.forEach { stream ->
            toVideoOption(stream, isVideoOnly = false)?.let { candidates.add(it) }
        }

        // Deduplicate per height, preferring hardware-friendly codecs (H.264 > VP9 > other > AV1),
        // then higher FPS, then video-only adaptive (usually higher bitrate) when audio is available.
        return candidates
            .groupBy { it.height }
            .mapNotNull { (_, group) ->
                group.maxWithOrNull(
                    compareBy<VideoOption> { it.codecScore }
                        .thenBy { it.fps }
                        .thenBy { if (it.isVideoOnly) 1 else 0 }
                )
            }
            .sortedBy { it.height }
    }

    private fun buildMuxedOptions(info: StreamInfo): List<VideoOption> {
        return info.videoStreams
            .mapNotNull { toVideoOption(it, isVideoOnly = false) }
            .groupBy { it.height }
            .mapNotNull { (_, group) ->
                group.maxWithOrNull(
                    compareBy<VideoOption> { it.codecScore }
                        .thenBy { it.fps }
                )
            }
            .sortedBy { it.height }
    }

    private fun toVideoOption(stream: VideoStream, isVideoOnly: Boolean): VideoOption? {
        val url = stream.content?.takeIf { it.isNotBlank() } ?: return null
        val height = stream.height.takeIf { it > 0 }
            ?: HEIGHT_REGEX.find(stream.resolution.orEmpty())?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: return null
        if (height <= 0) return null

        val codecScore = scoreCodec(stream)
        return VideoOption(
            url = url,
            height = height,
            isVideoOnly = isVideoOnly,
            fps = stream.fps.coerceAtLeast(0),
            codecScore = codecScore
        )
    }

    private fun scoreCodec(stream: VideoStream): Int {
        val codec = stream.codec.orEmpty().lowercase(Locale.US)
        val format = stream.format
        return when {
            codec.contains("av01") || codec.contains("av1") -> 0
            codec.contains("avc") || codec.contains("h264") -> 3
            format == MediaFormat.MPEG_4 -> 3
            codec.contains("vp9") || codec.contains("vp09") || format == MediaFormat.WEBM -> 2
            else -> 1
        }
    }

    private object HttpUrlConnectionDownloader : Downloader() {
        override fun execute(request: Request): Response {
            val url = URL(request.url())
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = request.httpMethod()
                connectTimeout = HTTP_CONNECT_TIMEOUT_MS
                readTimeout = HTTP_READ_TIMEOUT_MS
                instanceFollowRedirects = true
            }

            var hasUserAgent = false
            request.headers().forEach { (key, values) ->
                if (key.equals("User-Agent", ignoreCase = true)) {
                    hasUserAgent = true
                }
                values.forEach { value ->
                    conn.addRequestProperty(key, value)
                }
            }
            if (!hasUserAgent) {
                conn.setRequestProperty("User-Agent", DEFAULT_USER_AGENT)
            }

            val dataToSend = request.dataToSend()
            if (dataToSend != null) {
                conn.doOutput = true
                conn.outputStream.use { it.write(dataToSend) }
            }

            try {
                val code = conn.responseCode
                if (code == 429) {
                    throw ReCaptchaException("reCaptcha Challenge requested", request.url())
                }

                val stream = if (code >= 400) conn.errorStream else conn.inputStream
                val body = stream?.use { input ->
                    val out = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        out.write(buffer, 0, read)
                    }
                    out.toString(Charsets.UTF_8.name())
                }.orEmpty()

                val responseHeaders = mutableMapOf<String, List<String>>()
                conn.headerFields.forEach { (key, values) ->
                    if (key != null && values != null) {
                        responseHeaders[key] = values
                    }
                }

                return Response(
                    code,
                    conn.responseMessage.orEmpty(),
                    responseHeaders,
                    body,
                    conn.url.toString()
                )
            } finally {
                conn.disconnect()
            }
        }
    }
}
