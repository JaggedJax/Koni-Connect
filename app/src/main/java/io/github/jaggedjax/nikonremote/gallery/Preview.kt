package io.github.jaggedjax.nikonremote.gallery

import android.media.ExifInterface
import io.github.jaggedjax.nikonremote.ptp.CardItem
import io.github.jaggedjax.nikonremote.ptp.JpegScan
import io.github.jaggedjax.nikonremote.ptp.MediaKind
import io.github.jaggedjax.nikonremote.ptp.NikonCamera
import io.github.jaggedjax.nikonremote.ptp.OpCode
import io.github.jaggedjax.nikonremote.ptp.PtpSession
import kotlinx.coroutines.CancellationException

data class ExifSummary(
    val camera: String?,
    val exposure: String?,
    val aperture: String?,
    val iso: String?,
    val focalLength: String?,
)

/** [orientation] is the EXIF orientation tag (1 = upright) of the file the preview came from. */
class Preview(val jpeg: ByteArray?, val exif: ExifSummary?, val orientation: Int = 1)

/** Loads a screen-sized preview without downloading the whole file (guide 5.5). */
class PreviewLoader(private val camera: NikonCamera, private val session: PtpSession, private val supported: (Int) -> Boolean) {

    suspend fun load(item: CardItem): Preview {
        var jpeg: ByteArray? = null
        if (item.kind != MediaKind.VIDEO && supported(OpCode.NIKON_GET_LARGE_THUMB)) {
            jpeg = tryOrNull { camera.getLargeThumb(item.handle).let { JpegScan.largest(it) } }
        }
        val head = if (item.kind == MediaKind.VIDEO) null else {
            val want = if (jpeg == null) FULL_HEAD else EXIF_HEAD
            tryOrNull { session.getPartialObject(item.handle, 0, minOf(want.toLong(), item.size)) }
        }
        if (jpeg == null && head != null) {
            // A truncated in-camera JPEG would otherwise yield only its nested EXIF thumbnail.
            jpeg = if (item.kind == MediaKind.JPEG && head.size < item.size) JpegScan.outer(head) else JpegScan.largest(head)
        }
        if (jpeg == null) jpeg = tryOrNull { session.getThumb(item.handle) }
        return Preview(jpeg, head?.let(::readExif), head?.let(::readOrientation) ?: 1)
    }

    private fun readOrientation(head: ByteArray): Int = runCatching {
        ExifInterface(head.inputStream()).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

    private fun readExif(head: ByteArray): ExifSummary? = runCatching {
        val e = ExifInterface(head.inputStream())
        ExifSummary(
            camera = listOfNotNull(e.getAttribute(ExifInterface.TAG_MAKE), e.getAttribute(ExifInterface.TAG_MODEL))
                .joinToString(" ").ifBlank { null },
            exposure = e.getAttribute(ExifInterface.TAG_EXPOSURE_TIME)?.toDoubleOrNull()?.takeIf { it > 0 }?.let {
                if (it <= 0.5) "1/${Math.round(1 / it)} s" else "${it.toBigDecimal().stripTrailingZeros().toPlainString()} s"
            },
            aperture = e.getAttribute(ExifInterface.TAG_F_NUMBER)?.let { "f/$it" },
            iso = e.getAttribute(ExifInterface.TAG_ISO_SPEED_RATINGS)?.let { "ISO $it" },
            focalLength = e.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, 0.0).takeIf { it > 0 }
                ?.let { "${Math.round(it)} mm" },
        )
    }.getOrNull()

    private inline fun <T> tryOrNull(block: () -> T?): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    private companion object {
        const val FULL_HEAD = 2 * 1024 * 1024
        const val EXIF_HEAD = 128 * 1024
    }
}
