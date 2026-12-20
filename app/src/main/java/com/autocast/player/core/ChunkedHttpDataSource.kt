package com.autocast.player.core

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.TransferListener
import java.io.IOException
import kotlin.math.min

/**
 * Splits long YouTube (googlevideo.com) progressive/adaptive HTTP requests into small
 * HTTP Range chunks so YouTube's CDN does not throttle long-lived single GET streams.
 */
@OptIn(UnstableApi::class)
class ChunkedHttpDataSource(
    private val upstream: DefaultHttpDataSource,
    private val chunkSizeBytes: Long = DEFAULT_CHUNK_SIZE_BYTES
) : DataSource {

    class Factory(
        private val upstreamFactory: DefaultHttpDataSource.Factory,
        private val chunkSizeBytes: Long = DEFAULT_CHUNK_SIZE_BYTES
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            ChunkedHttpDataSource(upstreamFactory.createDataSource(), chunkSizeBytes)
    }

    private var baseSpec: DataSpec? = null
    private var currentPosition: Long = 0L
    private var bytesRemainingTotal: Long = C.LENGTH_UNSET.toLong()
    private var chunkBytesRemaining: Long = 0L
    private var chunkingActive: Boolean = false

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    @Throws(IOException::class)
    override fun open(dataSpec: DataSpec): Long {
        baseSpec = dataSpec
        currentPosition = dataSpec.position
        val isGoogleVideo = dataSpec.uri.host.orEmpty().contains("googlevideo.com", ignoreCase = true)
        val shouldChunk = isGoogleVideo &&
            (dataSpec.length == C.LENGTH_UNSET.toLong() || dataSpec.length > chunkSizeBytes)

        if (!shouldChunk) {
            chunkingActive = false
            return upstream.open(dataSpec)
        }

        chunkingActive = true
        val initialLength = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
            min(dataSpec.length, chunkSizeBytes)
        } else {
            chunkSizeBytes
        }
        val firstChunkSpec = dataSpec.buildUpon()
            .setPosition(currentPosition)
            .setLength(initialLength)
            .build()

        val openedChunkBytes = upstream.open(firstChunkSpec)
        chunkBytesRemaining = openedChunkBytes

        val totalFromHeader = parseTotalLengthFromContentRange(upstream.responseHeaders)
        bytesRemainingTotal = when {
            dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
            totalFromHeader != null && totalFromHeader > currentPosition -> totalFromHeader - currentPosition
            else -> C.LENGTH_UNSET.toLong()
        }
        return bytesRemainingTotal
    }

    @Throws(IOException::class)
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (!chunkingActive) {
            return upstream.read(buffer, offset, length)
        }
        if (bytesRemainingTotal == 0L) return C.RESULT_END_OF_INPUT

        val toRead = if (bytesRemainingTotal != C.LENGTH_UNSET.toLong()) {
            min(length.toLong(), bytesRemainingTotal).toInt()
        } else {
            length
        }

        var read = upstream.read(buffer, offset, toRead)
        if (read == C.RESULT_END_OF_INPUT) {
            if (bytesRemainingTotal != C.LENGTH_UNSET.toLong() && bytesRemainingTotal > 0L) {
                if (!openNextChunk()) return C.RESULT_END_OF_INPUT
                read = upstream.read(buffer, offset, toRead)
            } else if (bytesRemainingTotal == C.LENGTH_UNSET.toLong() && chunkBytesRemaining == 0L) {
                if (!openNextChunk()) return C.RESULT_END_OF_INPUT
                read = upstream.read(buffer, offset, toRead)
            }
        }

        if (read > 0) {
            currentPosition += read
            if (bytesRemainingTotal != C.LENGTH_UNSET.toLong()) {
                bytesRemainingTotal = (bytesRemainingTotal - read).coerceAtLeast(0L)
            }
            if (chunkBytesRemaining != C.LENGTH_UNSET.toLong()) {
                chunkBytesRemaining = (chunkBytesRemaining - read).coerceAtLeast(0L)
            }
        }
        return read
    }

    @Throws(IOException::class)
    private fun openNextChunk(): Boolean {
        val spec = baseSpec ?: return false
        upstream.close()
        val nextLen = if (bytesRemainingTotal != C.LENGTH_UNSET.toLong()) {
            min(bytesRemainingTotal, chunkSizeBytes)
        } else {
            chunkSizeBytes
        }
        if (nextLen <= 0L) return false
        val nextSpec = spec.buildUpon()
            .setPosition(currentPosition)
            .setLength(nextLen)
            .build()
        val opened = upstream.open(nextSpec)
        chunkBytesRemaining = opened
        return opened != 0L
    }

    override fun getUri(): Uri? = upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    @Throws(IOException::class)
    override fun close() {
        baseSpec = null
        chunkingActive = false
        bytesRemainingTotal = C.LENGTH_UNSET.toLong()
        chunkBytesRemaining = 0L
        upstream.close()
    }

    private fun parseTotalLengthFromContentRange(headers: Map<String, List<String>>): Long? {
        val value = headers.entries
            .firstOrNull { it.key.equals("Content-Range", ignoreCase = true) }
            ?.value
            ?.firstOrNull()
            ?: return null
        val slashIdx = value.lastIndexOf('/')
        if (slashIdx < 0 || slashIdx >= value.length - 1) return null
        return value.substring(slashIdx + 1).trim().toLongOrNull()
    }

    companion object {
        private const val DEFAULT_CHUNK_SIZE_BYTES = 2L * 1024L * 1024L // 2 MB per Range request
    }
}
