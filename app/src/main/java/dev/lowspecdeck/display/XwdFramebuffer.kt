package dev.lowspecdeck.display

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

class FramebufferFormatException(message: String) : IOException(message)

/**
 * Reads the screen of an Xvfb server started with `-fbdir`. Xvfb keeps its framebuffer in a memory-mapped
 * file named `Xvfb_screen0` in that directory, in the X11 "xwd" layout: a 25-word big-endian header, the
 * window name, colormap entries, then the pixels. Because the rootfs is an ordinary directory in the app's
 * private storage, the app can map that file directly. No GPU, no extra X client, no socket protocol.
 *
 * Only the layout Xvfb produces for `WxHx24` on a little-endian host is accepted (32 bits per pixel,
 * ZPixmap, LSB first, masks 0xFF0000/0xFF00/0xFF); anything else is rejected rather than guessed.
 * Measured cost is a plain memory copy plus an alpha OR per pixel.
 */
class XwdFramebuffer(private val file: File) : Closeable {
    data class Header(val width: Int, val height: Int, val bytesPerLine: Int, val dataOffset: Int) {
        val pixelBytes: Long get() = bytesPerLine.toLong() * height
    }

    private var raf: RandomAccessFile? = null
    private var map: MappedByteBuffer? = null
    var header: Header? = null
        private set

    fun open(): Header {
        close()
        val r = RandomAccessFile(file, "r")
        try {
            val len = r.length()
            val head = ByteArray(minOf(len, 4096L).toInt())
            r.readFully(head)
            val h = parseHeader(head)
            if (h.dataOffset + h.pixelBytes > len) throw FramebufferFormatException("Framebuffer file is shorter than its header claims")
            map = r.channel.map(FileChannel.MapMode.READ_ONLY, 0, h.dataOffset + h.pixelBytes)
            raf = r
            header = h
            return h
        } catch (e: Exception) {
            runCatching { r.close() }
            throw e
        }
    }

    /** Copies the current frame into [dst] (size width*height) as opaque ARGB ints, ready for Bitmap.setPixels. */
    fun readFrame(dst: IntArray) {
        val h = header ?: throw IllegalStateException("not open")
        val m = map ?: throw IllegalStateException("not open")
        require(dst.size >= h.width * h.height) { "dst too small" }
        val ints = m.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        for (row in 0 until h.height) {
            ints.position(h.dataOffset + row * h.bytesPerLine)
            ints.asIntBuffer().get(dst, row * h.width, h.width)
        }
        for (i in 0 until h.width * h.height) dst[i] = dst[i] or ALPHA
    }

    override fun close() {
        map = null
        header = null
        runCatching { raf?.close() }
        raf = null
    }

    companion object {
        private const val ALPHA = -0x1000000 // 0xFF000000
        private const val XWD_COLOR_BYTES = 12
        private const val HEADER_WORDS = 25

        fun parseHeader(bytes: ByteArray): Header {
            if (bytes.size < HEADER_WORDS * 4) throw FramebufferFormatException("Framebuffer file too small for an XWD header")
            val b = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
            fun w(i: Int) = b.getInt(i * 4)
            val headerSize = w(0); val version = w(1); val format = w(2); val width = w(4); val height = w(5)
            val byteOrder = w(7); val bpp = w(11); val bpl = w(12)
            val red = w(14); val green = w(15); val blue = w(16); val ncolors = w(19)
            if (version != 7) throw FramebufferFormatException("Unsupported XWD version $version")
            if (format != 2) throw FramebufferFormatException("Unsupported pixmap format $format (need ZPixmap)")
            if (bpp != 32) throw FramebufferFormatException("Unsupported bits per pixel $bpp (need 32; start Xvfb with depth 24)")
            if (byteOrder != 0) throw FramebufferFormatException("Unsupported image byte order $byteOrder (need LSB first)")
            if (red != 0xFF0000 || green != 0x00FF00 || blue != 0x0000FF) throw FramebufferFormatException("Unsupported colour masks")
            if (width !in 1..8192 || height !in 1..8192) throw FramebufferFormatException("Implausible size ${width}x$height")
            if (bpl < width * 4) throw FramebufferFormatException("bytes_per_line too small")
            if (headerSize < HEADER_WORDS * 4 || ncolors < 0 || ncolors > 65536) throw FramebufferFormatException("Corrupt XWD header")
            return Header(width, height, bpl, headerSize + ncolors * XWD_COLOR_BYTES)
        }
    }
}
