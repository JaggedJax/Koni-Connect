package io.github.jaggedjax.nikonremote.ptp

import java.io.OutputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Copies one object to an [OutputStream]. Small files stream with GetObject; files over
 * [streamLimit], or any download resumed from a non-zero offset, use GetPartialObject ranges.
 * With [chunked] every file uses ranges, so other operations can interleave and cancellation takes effect
 * between ranges.
 */
class ObjectDownloader(
    private val session: PtpSession,
    private val streamLimit: Long = 32L * 1024 * 1024,
    private val rangeSize: Long = 1L * 1024 * 1024,
    private val chunked: Boolean = false,
) {
    /**
     * Writes bytes [startOffset] until the end to [out] and returns the total object bytes held
     * afterwards (including [startOffset]). [onProgress] receives (done, total) in object bytes.
     */
    suspend fun download(
        handle: Long,
        size: Long,
        out: OutputStream,
        startOffset: Long = 0,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): Long {
        require(startOffset == 0L || size > 0) { "Cannot resume an object of unknown size" }
        if (startOffset == 0L && (size <= 0 || (!chunked && size <= streamLimit))) {
            var done = 0L
            session.getObject(handle) { chunk, _, total ->
                out.write(chunk)
                done += chunk.size
                onProgress(done, if (total > 0) total else size)
            }
            return done
        }
        var done = startOffset
        while (done < size) {
            currentCoroutineContext().ensureActive()
            val n = minOf(rangeSize, size - done)
            val part = session.getPartialObject(handle, done, n)
            if (part.isEmpty()) throw PtpException("Camera returned no data at offset $done")
            out.write(part)
            done += part.size
            onProgress(done, size)
        }
        return done
    }
}
