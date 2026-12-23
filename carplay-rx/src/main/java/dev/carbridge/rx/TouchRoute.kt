package dev.carbridge.rx

import app.ft.projection.CarTouch
import com.shilapi.xcertplay.airplay.AirPlayContact
import com.shilapi.xcertplay.airplay.AirPlayHid
import com.shilapi.xcertplay.airplay.AirPlayTouchSlots
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** ICCOA supplies two array positions. Keep stable ids after either position is lifted. */
internal class PointerIds {
    private val ids = mutableListOf<Int>()

    fun clear() = ids.clear()

    fun translate(event: CarTouch, width: Int, height: Int): List<AirPlayContact>? {
        val two = event.x2 >= 0 && event.y2 >= 0
        when (event.action) {
            CarTouch.CANCEL -> {
                clear()
                return emptyList()
            }
            CarTouch.DOWN -> {
                clear()
                ids.add(0)
            }
            CarTouch.POINTER_DOWN -> {
                if (!two || ids.size != 1 || event.index !in 0..1) return null
                ids.add(event.index, 1 - ids[0])
            }
            CarTouch.POINTER_UP -> if (!two || ids.size != 2 || event.index !in 0..1) return null
            CarTouch.MOVE, CarTouch.UP -> if (ids.isEmpty()) return null
            else -> return null
        }
        if (!two && ids.size == 2 && event.action == CarTouch.MOVE) return null
        val contacts = ids.mapIndexed { index, id ->
            val x = if (index == 0 || !two) event.x else event.x2
            val y = if (index == 0 || !two) event.y else event.y2
            val down = event.action != CarTouch.UP &&
                !(event.action == CarTouch.POINTER_UP && event.index == index)
            AirPlayContact(id, (x.toDouble() / width).coerceIn(0.0, 1.0),
                (y.toDouble() / height).coerceIn(0.0, 1.0), down)
        }
        if (event.action == CarTouch.POINTER_UP) ids.removeAt(event.index)
        if (event.action == CarTouch.UP) clear()
        return contacts
    }
}

/** Only coalesce adjacent movements. No network writes on the Android input thread. */
internal class TouchRoute(private val send: (List<AirPlayContact>) -> Boolean) : AutoCloseable {
    private data class Action(val contacts: List<AirPlayContact>, val move: Boolean)
    private val queue = ArrayDeque<Action>()
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "CarBridge-HID") }
    private var active = false
    private var closed = false
    private var busy = false
    val sent = AtomicInteger()
    val failed = AtomicInteger()

    @Synchronized fun post(contacts: List<AirPlayContact>, move: Boolean) {
        if (closed) return
        if (move && queue.lastOrNull()?.move == true) queue.removeLast()
        if (queue.size >= 64) {
            // An unavailable phone must not leave a finger held indefinitely.
            queue.clear()
            queue.add(Action(emptyList(), false))
            failed.incrementAndGet()
        }
        active = contacts.any { it.down }
        queue.add(Action(contacts, move))
        if (!busy) {
            busy = true
            writer.execute {
                while (true) {
                    val next = synchronized(this) {
                        queue.removeFirstOrNull() ?: run {
                            busy = false
                            return@execute
                        }
                    }
                    if (runCatching { send(next.contacts) }.getOrDefault(false)) sent.incrementAndGet()
                    else failed.incrementAndGet()
                }
            }
        }
    }

    @Synchronized fun release() {
        if (active) post(emptyList(), false)
    }

    @Synchronized override fun close() {
        release()
        closed = true
        writer.shutdown()
    }
}

/** Offline endpoint only. Same slot allocator and 12-byte report encoder as AirPlaySession.sendTouch. */
class LocalHid(private val width: Int, private val height: Int) {
    private val slots = AirPlayTouchSlots(AirPlayHid.TOUCH_CONTACTS)
    @Volatile internal var report: ByteArray? = null
        private set
    val reportHex get() = report?.joinToString(" ") { "%02X".format(it.toInt() and 255) }

    fun encode(contacts: List<AirPlayContact>): Boolean {
        report = slots.report(contacts, width, height)
        return true
    }
}
