package dev.cmf.photostream

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/**
 * The temporary phone-to-watch image protocol (cmf-watch-sdk docs/bitmap-assets.md, "Streaming
 * images"): every chunk travels as one MSG (0x90A5) frame payload [slot, chunk] under channel key K:
 *
 *     START B5 01 w:u16le h:u16le
 *     DATA  B5 02 offset:u32le  payload (even length, at most 120 bytes)
 *     DONE  B5 03
 *
 * The offset is a byte offset into the row-major RGB565 image; the watch draws each chunk straight
 * into the framebuffer, centred on the round panel. Each MSG is acknowledged before the next one
 * goes out (the watch inbox is only four messages deep).
 */
object PhotoStream {
    const val MSG = 0x90A5
    const val ANY_SLOT = 0xFF
    const val MAGIC = 0xB5
    const val START = 1
    const val DATA = 2
    const val DONE = 3
    /** Payload bytes per DATA chunk: 6 header + 120 = 126 <= MSG_MAX 128. */
    const val CHUNK = 120
    /** Largest side sent: the visible disc is radius 233, a 300 px square fits inside it entirely. */
    const val MAX_SIDE = 300
    const val WATCH_SIDE = 466

    fun statusName(code: Int) = when (code) {
        0 -> "OK"
        1 -> "bad request"
        7 -> "no running app"
        8 -> "message buffer full"
        9 -> "app paused"
        else -> "refused ($code)"
    }

    /** Scales (never upscales) so the longer side is at most [max], keeping the aspect ratio. */
    fun fitSize(width: Int, height: Int, max: Int = MAX_SIDE): Pair<Int, Int> {
        require(width > 0 && height > 0) { "empty image $width x $height" }
        val scale = minOf(1f, max.toFloat() / maxOf(width, height))
        return maxOf(1, (width * scale).roundToInt()) to maxOf(1, (height * scale).roundToInt())
    }

    /** Decodes a picked photo, sampled to a manageable size, then fitted for the watch. */
    fun decode(content: ContentResolver, uri: Uri): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        // bounds mode returns a null bitmap on purpose: only the stream result would be null here,
        // so the old "?: return null" rejected every readable photo
        content.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_SIDE) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val raw = content.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null
        val (w, h) = fitSize(raw.width, raw.height)
        return if (raw.width == w && raw.height == h) raw else Bitmap.createScaledBitmap(raw, w, h, true)
    }

    fun pixels(bitmap: Bitmap): IntArray =
        IntArray(bitmap.width * bitmap.height).also {
            bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        }

    /** RGB565 little endian over ARGB [pixels], alpha flattened onto black (same as the PC sender). */
    fun rgb565(pixels: IntArray): ByteArray {
        val out = ByteArray(pixels.size * 2)
        for (i in pixels.indices) {
            val c = pixels[i]
            val a = (c ushr 24) and 0xFF
            val r = (((c shr 16) and 0xFF) * a) / 255
            val g = (((c shr 8) and 0xFF) * a) / 255
            val b = ((c and 0xFF) * a) / 255
            val v = ((r shr 3) shl 11) or ((g shr 2) shl 5) or (b shr 3)
            out[2 * i] = (v and 0xFF).toByte()
            out[2 * i + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }

    /** How many messages [messages] will send for a w*h RGB565 image (START + DATA* + DONE). */
    fun messageCount(width: Int, height: Int): Int {
        val bytes = width * height * 2
        return 2 + (bytes + CHUNK - 1) / CHUNK
    }

    /** START, one or more DATA, DONE. Same bytes as python -m wp2apps.stream. */
    fun messages(width: Int, height: Int, rgb: ByteArray): List<ByteArray> {
        require(width in 1..WATCH_SIDE && height in 1..WATCH_SIDE) {
            "image $width x $height outside 1..=$WATCH_SIDE"
        }
        require(rgb.size == width * height * 2) {
            "$width x $height needs " + (width * height * 2) + " pixel bytes, got " + rgb.size
        }
        val out = ArrayList<ByteArray>()
        out += byteArrayOf(
            MAGIC.toByte(), START.toByte(),
            width.toByte(), (width shr 8).toByte(),
            height.toByte(), (height shr 8).toByte(),
        )
        var offset = 0
        while (offset < rgb.size) {
            val n = minOf(CHUNK, rgb.size - offset)
            val head = byteArrayOf(
                MAGIC.toByte(), DATA.toByte(),
                (offset and 0xFF).toByte(), ((offset shr 8) and 0xFF).toByte(),
                ((offset shr 16) and 0xFF).toByte(), ((offset shr 24) and 0xFF).toByte(),
            )
            out += head + rgb.copyOfRange(offset, offset + n)
            offset += n
        }
        out += byteArrayOf(MAGIC.toByte(), DONE.toByte())
        return out
    }

    /** The slot of the app running on the watch, or null when nothing runs / no answer. */
    suspend fun runningSlot(link: WatchLink): Int? = link.ping()?.first?.takeIf { it != ANY_SLOT }

    /** Sends every message in order, each acknowledged; [progress] gets (sent, total). */
    suspend fun send(link: WatchLink, messages: List<ByteArray>, progress: (Int, Int) -> Unit) {
        messages.forEachIndexed { index, chunk ->
            var attempt = 0
            while (true) {
                val reply = link.call(MSG, byteArrayOf(ANY_SLOT.toByte()) + chunk)
                    ?: error("watch did not answer message " + (index + 1) + " of " + messages.size + " — keep it awake and retry")
                if (reply.isEmpty()) error("empty reply for message " + (index + 1))
                val status = reply[0].toInt() and 0xFF
                if (status == 0) break
                if (status == 8 && ++attempt < 5) {
                    delay(50) // the four-deep inbox was full: it drains while the app runs
                    continue
                }
                throw IllegalStateException("watch refused message " + (index + 1) + ": " + statusName(status))
            }
            progress(index + 1, messages.size)
        }
    }
}
