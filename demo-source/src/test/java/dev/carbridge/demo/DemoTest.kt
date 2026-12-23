package dev.carbridge.demo

import app.ft.projection.CarTouch
import dev.carbridge.rx.M2Recording
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class DemoTest {
    private val grid = Grid(1920, 1080)
    private fun event(kind: Int, n: Int) = CarTouch(kind, grid.x(n) + grid.cellWidth / 2, grid.y(n) + grid.cellHeight / 2)
    private fun TouchReport.tap(n: Int) = accept(event(CarTouch.DOWN, n), grid).accept(event(CarTouch.UP, n), grid)

    @Test fun passThroughRequiresEncodedSizeAndCadenceRatherThanPanelSize() {
        val file = M2Recording.plan
        assertNull(ReplaySource.incompatibility(file))
        assertNull(ReplaySource.incompatibility(file.copy(contentWidth = 2764, contentHeight = 1426)))
        assertNotNull(ReplaySource.incompatibility(file.copy(streamWidth = 1280, streamHeight = 720)))
        assertNotNull(ReplaySource.incompatibility(file.copy(streamHeight = 720)))
        assertNotNull(ReplaySource.incompatibility(file.copy(fps = 25)))
    }

    @Test fun centersMatchRowMajorInEachGeometry() {
        for ((w, h) in listOf(320 to 240, 1280 to 720, 1920 to 720, 1920 to 1080)) {
            val g = Grid(w, h)
            for (n in 1..9) {
                val px = (w * ((n - 1) % 3 * 2 + 1)) / 6
                val py = (h * (29 + ((n - 1) / 3) * 26)) / 100
                assertEquals(n, g.hit(px, py))
            }
            assertEquals(0, g.hit(w / 2, 0))
            assertEquals(0, g.hit(0, h / 2))
            assertEquals(0, g.hit(w, h))
        }
    }

    @Test fun compatibleSlicesAndTapRegionsAreAligned() {
        for (h in listOf(720, 1080)) {
            val g = Grid(h * 16 / 9, h, compatible = true)
            assertEquals(0, g.top % 16)
            assertEquals(0, g.hit(g.width / 2, g.top - 1))
            assertEquals(0, g.hit(g.width / 2, 7 * g.top))
            for (n in 1..9) {
                val px = g.width * (((n - 1) % 3) * 2 + 1) / 6
                val py = g.top * (2 + 2 * ((n - 1) / 3))
                assertEquals(n, g.hit(px, py))
                assertEquals(0, g.hit(px, py - g.top))
            }
        }
    }

    @Test fun repeatTapCannotPassTheOtherEightTargets() {
        var t = TouchReport()
        repeat(40) { t = t.tap(4) }
        assertEquals(1, t.completed)
        assertEquals(36, t.sequence.length)
        assertEquals(80, t.events)
        for (n in 9 downTo 1) t = t.tap(n)
        assertEquals(9, t.completed)
        assertTrue(t.sequence.endsWith("987654321"))
    }

    @Test fun cancelDragOrOrphanReleaseNeverCreatesATap() {
        val down = TouchReport().accept(event(CarTouch.DOWN, 2), grid)
        val up = event(CarTouch.UP, 2)
        for (e in listOf(event(CarTouch.CANCEL, 2), event(CarTouch.MOVE, 1),
                event(CarTouch.POINTER_DOWN, 2), event(CarTouch.UP, 3))) {
            assertEquals(0, down.accept(e, grid).accept(up, grid).completed)
        }
        assertEquals(0, TouchReport().accept(up, grid).completed)
    }

    @Test fun twoSecondsOfStereoPcmContainExactlyOneRampedTone() {
        val samples = mutableListOf<Int>()
        repeat(100) { i ->
            val data = TestSignal.block(i.toLong(), true)
            assertEquals(3840, data.size)
            assertTrue(TestSignal.block(i.toLong(), false).all { it.toInt() == 0 })
            val buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
            while (buffer.hasRemaining()) {
                val left = buffer.short
                assertEquals(left, buffer.short)
                samples.add(left.toInt())
            }
        }
        assertEquals(96000, samples.size)
        assertEquals(0, samples.first())
        assertTrue(samples.drop(7680).all { it == 0 })
        assertEquals(2048, samples.max())
        // Count full cycles inside the flat 100 ms segment, excluding ramp-to-silence crossings.
        val middle = samples.subList(1440, 6241)
        assertEquals(66, middle.zipWithNext().count { (a, b) -> a < 0 && b >= 0 })
        assertArrayEquals(TestSignal.block(0, true), TestSignal.block(100, true))
    }
}
