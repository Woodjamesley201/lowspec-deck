package dev.lowspecdeck.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class DisplayTest {
    @get:Rule val tmp = TemporaryFolder()

    /** Builds an XWD file the way Xvfb lays it out: 25 big-endian words, name, colormap, little-endian BGRX pixels. */
    private fun xwd(w: Int, h: Int, bpl: Int = w * 4, bpp: Int = 32, ncolors: Int = 256, pixel: (Int, Int) -> Int = { x, y -> (x shl 8) or y }): ByteArray {
        val name = "Xvfb screen 0\u0000".toByteArray()
        val headerSize = 25 * 4 + name.size
        val hdr = ByteBuffer.allocate(25 * 4).order(ByteOrder.BIG_ENDIAN)
        val words = intArrayOf(headerSize, 7, 2, 24, w, h, 0, 0, 32, 0, 32, bpp, bpl, 4, 0xFF0000, 0x00FF00, 0x0000FF, 8, 256, ncolors, w, h, 0, 0, 0)
        words.forEach { hdr.putInt(it) }
        val out = ByteArrayOutputStream()
        out.write(hdr.array()); out.write(name); out.write(ByteArray(ncolors * 12))
        val px = ByteBuffer.allocate(bpl * h).order(ByteOrder.LITTLE_ENDIAN)
        for (y in 0 until h) { for (x in 0 until w) px.putInt(y * bpl + x * 4, pixel(x, y) and 0xFFFFFF) }
        out.write(px.array())
        return out.toByteArray()
    }

    @Test fun parsesHeaderAndDataOffset() {
        val h = XwdFramebuffer.parseHeader(xwd(4, 3))
        assertEquals(4, h.width); assertEquals(3, h.height); assertEquals(16, h.bytesPerLine)
        assertEquals(100 + 14 + 256 * 12, h.dataOffset)
    }

    @Test fun readsPixelsAndForcesOpaqueAlpha() {
        val f = tmp.newFile("Xvfb_screen0").also { it.writeBytes(xwd(5, 4)) }
        XwdFramebuffer(f).use { fb ->
            fb.open()
            val dst = IntArray(20)
            fb.readFrame(dst)
            assertEquals(0xFF000000.toInt() or ((2 shl 8) or 3), dst[3 * 5 + 2])
            assertTrue(dst.all { (it ushr 24) == 0xFF })
        }
    }

    @Test fun honoursRowPadding() {
        val f = tmp.newFile("padded").also { it.writeBytes(xwd(3, 2, bpl = 16)) }
        XwdFramebuffer(f).use { fb ->
            fb.open()
            val dst = IntArray(6); fb.readFrame(dst)
            assertEquals(0xFF000000.toInt() or ((2 shl 8) or 1), dst[1 * 3 + 2])
        }
    }

    @Test fun rejectsUnsupportedLayoutsInsteadOfGuessing() {
        assertThrows(FramebufferFormatException::class.java) { XwdFramebuffer.parseHeader(xwd(4, 4, bpp = 16)) }
        assertThrows(FramebufferFormatException::class.java) { XwdFramebuffer.parseHeader(ByteArray(10)) }
        val bad = xwd(4, 4); bad[7] = 6 // file_version = 6
        assertThrows(FramebufferFormatException::class.java) { XwdFramebuffer.parseHeader(bad) }
    }

    @Test fun truncatedFileIsRejectedOnOpen() {
        val full = xwd(10, 10)
        val f = tmp.newFile("short").also { it.writeBytes(full.copyOf(full.size - 50)) }
        assertThrows(FramebufferFormatException::class.java) { XwdFramebuffer(f).open() }
    }

    @Test fun xdotoolCommandsAreInjectionSafe() {
        assertEquals("mousemove 10 20", XdotoolCommands.move(10, 20))
        assertEquals("mousemove 0 0", XdotoolCommands.move(-5, -1))
        assertEquals("click --repeat 2 1", XdotoolCommands.click(1, 2))
        assertThrows(IllegalArgumentException::class.java) { XdotoolCommands.key("Return; rm -rf /") }
        assertEquals("key --clearmodifiers Return", XdotoolCommands.key("Return"))
        assertEquals("type --delay 12 -- 'it'\\''s; \$(id)'", XdotoolCommands.type("it's; \$(id)"))
        assertNull(XdotoolCommands.type("\n\t"))
        assertEquals("type --delay 12 -- 'ab'", XdotoolCommands.type("a\nb"))
    }
}
