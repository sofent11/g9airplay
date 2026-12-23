package dev.carbridge.rx

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.shilapi.xcertplay.iap2.wire.Iap2Frame
import com.shilapi.xcertplay.media.CarPlayPlaybackStatus
import com.shilapi.xcertplay.transport.Iap2ArtworkTransfer
import com.shilapi.xcertplay.transport.Iap2FileTransferReceiver
import dev.carbridge.core.NowPlaying
import java.io.ByteArrayOutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Owned by one CarPlaySource. All state changes run under the source lock. */
internal class PhoneMusic {
    private val status = CarPlayPlaybackStatus()
    private val worker = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(2),
        { Thread(it, "CarBridge-artwork") }, ThreadPoolExecutor.DiscardOldestPolicy())
    private data class Cover(val bytes: ByteArray, val receivedNs: Long)
    private val early = linkedMapOf<Int, Cover>()
    private var cover: ByteArray? = null
    private var updates = 0L
    private var rejected = 0L
    var current: NowPlaying? = null
        private set

    val summary: String get() {
        val item = current
        val state = when {
            item == null -> "等待歌名"
            item.playing -> "播放"
            else -> "暂停或未播放"
        }
        return "iAP2 0x5001 收到 $updates 次 · $state · 歌名${if (item == null) "无" else "有"} · 歌手${if (item?.artist.isNullOrEmpty()) "无" else "有"}" +
            " · 封面 ${cover?.size ?: 0} B · 无效封面 $rejected"
    }

    fun accept(frame: Iap2Frame): Boolean {
        if (frame.messageId != CarPlayPlaybackStatus.NOW_PLAYING_UPDATE) return false
        updates++
        val before = status.nowPlaying
        val next = status.acceptUpdate(frame) ?: return false
        if (next.artworkTransferId != before.artworkTransferId || before.title != null && next.title != before.title) {
            // The file and its announcement travel on different iAP2 sessions, in either order.
            cover = next.artworkTransferId?.let(early::remove)
                ?.takeIf { System.nanoTime() - it.receivedNs < 10_000_000_000L }?.bytes
        }
        return refresh()
    }

    fun decode(transfer: Iap2ArtworkTransfer, deliver: (Int, ByteArray?) -> Unit) {
        worker.execute {
            val bytes = try { thumbnail(transfer.bytes) } catch (_: RuntimeException) { null }
            deliver(transfer.id, bytes)
        }
    }

    fun artwork(id: Int, bytes: ByteArray?): Boolean {
        early.remove(id)
        if (bytes == null) rejected++
        if (id != status.nowPlaying.artworkTransferId) {
            if (bytes != null) {
                early[id] = Cover(bytes, System.nanoTime())
                if (early.size > 3) early.remove(early.keys.first())
            }
            return false
        }
        if (cover.contentEquals(bytes)) return false
        cover = bytes
        return refresh()
    }

    private fun refresh(): Boolean {
        val info = status.nowPlaying
        val next = info.title?.let {
            NowPlaying(it, info.artist.orEmpty(), info.album.orEmpty(), info.durationMillis ?: 0,
                info.elapsedMillis ?: 0, info.playing, cover)
        }
        if (next == current) return false
        current = next
        return true
    }

    fun close() {
        worker.shutdownNow()
        early.clear()
        current = null
        cover = null
        status.clearAll()
    }

    // Bound both decode memory and traffic on the channel shared with heartbeats.
    private fun thumbnail(bytes: ByteArray): ByteArray? {
        if (bytes.isEmpty() || bytes.size > Iap2FileTransferReceiver.DEFAULT_MAXIMUM_ARTWORK_BYTES) return null
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        if (options.outWidth !in 1..8192 || options.outHeight !in 1..8192) return null
        options.inJustDecodeBounds = false
        options.inSampleSize = 1
        while (maxOf(options.outWidth, options.outHeight) > 384 * options.inSampleSize) {
            options.inSampleSize *= 2
        }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
        try {
            val output = ByteArrayOutputStream()
            for (quality in intArrayOf(84, 60)) {
                output.reset()
                if (bitmap.compress(Bitmap.CompressFormat.JPEG, quality, output) && output.size() in 1..49152)
                    return output.toByteArray()
            }
            return null
        } finally {
            bitmap.recycle()
        }
    }
}
