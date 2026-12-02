package be.oo2.kvmdroid

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test fun keyboardReport() {
        assertArrayEquals(bytes(1, 0x05, 0, 0x4C, 0, 0, 0, 0, 0), Hid.keyboard(listOf(0x4C), 0x05))
        val k = KeyState()
        assertTrue(k.press(0xE0)); assertFalse(k.press(0xE0))
        (4..10).forEach { k.press(it) } // 7 keys: oldest dropped
        assertEquals(listOf(5, 6, 7, 8, 9, 10), k.keys)
        assertEquals(1, k.mods)
        assertTrue(k.release(0xE0)); assertEquals(0, k.mods)
    }

    @Test fun routerPointer() {
        val r = Hid.routerPointer(1, 0x01020304, 0x21, Hid.MAX, 0, -1)
        assertArrayEquals(
            bytes(3, 1, 2, 3, 0, 1, 0, 0, 0, 4, 3, 2, 1, 0x01, 0xFF, 0xFF, 0, 0, 0xFF, 0xFF), r,
        )
        assertEquals(32768, Hid.scale(16384))
        assertArrayEquals(bytes(2, 1, 1, 0, 0, 0x80, 0xFF), Hid.legacyPointer(1, 0, 40000, -1))
    }

    @Test fun annexB() {
        val au = bytes(0, 0, 0, 1, 0x40, 1, 0xAA, 0, 0, 1, 0x42, 1, 0xBB, 0, 0, 0, 1, 0x44, 1, 0xCC, 0, 0, 1, 0x26, 1, 0xDD, 0)
        val nals = AnnexB.nalUnits(au)
        assertEquals(listOf(4..6, 10..12, 17..19, 23..25), nals)
        assertEquals(listOf(32, 33, 34, 19), nals.map { AnnexB.type(au[it.first], true) })
        val msg = ByteArray(9) + au
        val ps = ParamSets(true)
        assertTrue(ps.scan(msg, 9))
        assertTrue(ps.complete)
        assertArrayEquals(bytes(0, 0, 0, 1, 0x40, 1, 0xAA, 0, 0, 0, 1, 0x42, 1, 0xBB, 0, 0, 0, 1, 0x44, 1, 0xCC), ps.csd().single())
        val avc = ParamSets(false)
        assertFalse(avc.scan(bytes(0, 0, 1, 0x67, 1, 0, 0, 1, 0x68, 2), 0))
        assertTrue(avc.complete)
        assertEquals(2, avc.csd().size)
    }

    @Test fun geometry() {
        val bounds = Box(0f, 0f, 2000f, 1000f)
        // 4:3 content in a 16:9 frame (pillarbox 12.5% each side).
        val content = Box(0.125f, 0f, 0.75f, 1f)
        val f = Geometry.frameRect(1920f, 1080f, content, bounds)
        // Content (1440x1080) fits 1333x1000 centered; whole frame is wider so bars fall outside.
        assertEquals(1000f, f.h, 0.5f)
        assertEquals(1777.8f, f.w, 0.5f)
        val left = f.x + content.x * f.w
        assertEquals((2000 - 1333.3f) / 2, left, 0.5f)
        assertEquals(0 to 0, Geometry.absolute(left, 0f, f, content))
        assertEquals(Hid.MAX to Hid.MAX, Geometry.absolute(left + 1333.3f + 50, 2000f, f, content))
        val (vx, vy) = Geometry.toView(Hid.MAX / 2, Hid.MAX / 2, f, content)
        assertEquals(1000f, vx, 1f); assertEquals(500f, vy, 1f)
        assertEquals(Box(-500f, 0f, 3000f, 1000f), Geometry.clampZoom(Box(100f, 50f, 3000f, 1000f).copy(x = -600f + 100f), bounds))
    }

    @Test fun contentDetector() {
        val w = 200; val h = 100
        val luma = IntArray(w * h) { i -> if (i % w in 25 until 175) 200 else 5 } // 12.5% pillars
        val box = ContentDetector.detect(luma, w, h)!!
        assertEquals(0.125f, box.x, 0.001f)
        assertEquals(0f, box.y, 0.001f)
        assertEquals(Box.FULL, ContentDetector.detect(IntArray(w * h) { 100 }, w, h))
        assertNull(ContentDetector.detect(IntArray(w * h) { 5 }, w, h)) // all black: unknown
        val t = ContentTracker()
        assertFalse(t.update(box)); assertTrue(t.update(box)); assertEquals(box, t.current)
        assertFalse(t.update(box.copy(x = box.x + 0.001f))); assertFalse(t.update(box.copy(x = box.x - 0.001f))) // jitter
    }

    @Test fun videoStatus() {
        assertEquals(HdmiStatus.NoSignal, HdmiStatus.parse("""{"event":"video-status","data":"-1"}"""))
        assertEquals(HdmiStatus.Normal, HdmiStatus.parse("""{"event":"video-status","data":"1"}"""))
        assertNull(HdmiStatus.parse("""{"event":"heartbeat","data":""}"""))
        assertNull(HdmiStatus.parse("garbage"))
    }

    @Test fun macSwap() {
        assertEquals(0xE3, KeyMap.swapCtrlCmd(0xE0)); assertEquals(0xE0, KeyMap.swapCtrlCmd(0xE3))
        assertEquals(0xE7, KeyMap.swapCtrlCmd(0xE4)); assertEquals(0x06, KeyMap.swapCtrlCmd(0x06))
    }

    @Test fun notches() {
        val n = NotchAccumulator(20f)
        assertEquals(0, n.add(15f)); assertEquals(1, n.add(10f)); assertEquals(-1, n.add(-30f))
    }
}
