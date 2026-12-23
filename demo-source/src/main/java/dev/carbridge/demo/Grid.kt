package dev.carbridge.demo

import app.ft.projection.CarTouch

/** Shared pixel bounds for drawing and hit testing. Header and margins never count. */
class Grid(val width: Int, val height: Int, val compatible: Boolean = false) {
    val left = width / 36
    // The compatibility pattern packs two complete H.264 slices into each row.
    val top = if (compatible) height * 2 / 15 else height * 15 / 100
    val cellWidth = (width - 2 * left) / 3
    val cellHeight = if (compatible) 2 * top else (height - top - height / 24) / 3
    val inset = minOf(cellWidth, cellHeight) / 35

    fun x(cell: Int) = left + ((cell - 1) % 3) * cellWidth
    fun y(cell: Int) = top + ((cell - 1) / 3) * cellHeight

    fun hit(px: Int, py: Int): Int = (1..9).firstOrNull {
        px in (x(it) + inset) until (x(it) + cellWidth - inset) &&
            py in (y(it) + inset) until (y(it) + cellHeight - inset)
    } ?: 0
}

data class TouchReport(
    val mask: Int = 0,
    val presses: Int = 0,
    val releases: Int = 0,
    val events: Int = 0,
    val sequence: String = "",
    val last: CarTouch? = null,
    val pressed: Int = 0
) {
    val completed get() = mask.countOneBits()
    fun passed(cell: Int) = (mask and (1 shl (cell - 1))) != 0

    /** A click is only accepted after down and up in the same cell. Drags cannot fill the grid. */
    fun accept(event: CarTouch, grid: Grid): TouchReport {
        val cell = grid.hit(event.x, event.y)
        val next = copy(events = events + 1, last = event)
        return when (event.action) {
            CarTouch.DOWN -> next.copy(presses = presses + 1, pressed = cell)
            CarTouch.MOVE -> if (cell == pressed) next else next.copy(pressed = 0)
            CarTouch.UP -> {
                val up = next.copy(pressed = 0, releases = releases + 1)
                if (pressed != 0 && cell == pressed)
                    up.copy(mask = mask or (1 shl (cell - 1)), sequence = (sequence + cell).takeLast(36))
                else up
            }
            else -> next.copy(pressed = 0)
        }
    }
}
