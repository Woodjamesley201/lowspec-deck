package dev.lowspecdeck.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission

class ExtractorAndElfTest {
    @get:Rule val tmp = TemporaryFolder()
    private val extractor = TarGzExtractor(JvmFileOps())
    private fun archive(vararg e: Archives.E) = File(tmp.root, "t.tar.gz").also { it.writeBytes(Archives.tarGz(*e)) }
    private fun out() = File(tmp.root, "out")

    @Test fun extractsFilesDirsSymlinksAndHardlinks() {
        val r = extractor.extract(archive(
            Archives.E.Dir("./usr"), Archives.E.Dir("./usr/bin"),
            Archives.E.FileE("./usr/bin/tool", "hi".toByteArray(), 0b111_101_101),
            Archives.E.Sym("./bin", "usr/bin"),
            Archives.E.Hard("./usr/bin/tool2", "./usr/bin/tool"),
        ), out())
        assertEquals(1, r.files); assertEquals(2, r.directories); assertEquals(1, r.symlinks); assertEquals(1, r.hardlinks)
        assertEquals("hi", File(out(), "usr/bin/tool").readText())
        assertEquals("hi", File(out(), "bin/tool").readText()) // through the relative symlink
        assertEquals("hi", File(out(), "usr/bin/tool2").readText())
        assertTrue(Files.getPosixFilePermissions(File(out(), "usr/bin/tool").toPath()).contains(PosixFilePermission.OWNER_EXECUTE))
    }

    @Test fun absoluteSymlinkTargetsAreStoredNotFollowed() {
        extractor.extract(archive(Archives.E.Sym("link", "/etc/passwd")), out())
        assertEquals("/etc/passwd", Files.readSymbolicLink(File(out(), "link").toPath()).toString())
    }

    @Test fun stripComponentsRemovesLeadingDirectory() {
        extractor.extract(archive(Archives.E.Dir("root"), Archives.E.FileE("root/bin/x", byteArrayOf(1))), out(), stripComponents = 1)
        assertTrue(File(out(), "bin/x").isFile)
        assertFalse(File(out(), "root").exists())
    }

    @Test fun rejectsParentTraversal() {
        try { extractor.extract(archive(Archives.E.FileE("../evil", byteArrayOf(1))), out()); fail() } catch (e: ExtractionException) { assertTrue(e.message!!.contains("traversal")) }
        assertFalse(File(tmp.root, "evil").exists())
    }

    @Test fun rejectsWritingThroughSymlinkedDirectory() {
        val outside = tmp.newFolder("outside")
        try {
            extractor.extract(archive(Archives.E.Sym("esc", outside.path), Archives.E.FileE("esc/pwned", byteArrayOf(1))), out())
            fail()
        } catch (e: ExtractionException) { assertTrue(e.message!!.contains("symlink")) }
        assertFalse(File(outside, "pwned").exists())
    }

    @Test fun unreadableOwnerBitsAreRepaired() {
        extractor.extract(archive(Archives.E.Dir("d", 0b000_000_000), Archives.E.FileE("d/f", byteArrayOf(1), 0b000_000_000)), out())
        assertTrue(File(out(), "d").canRead() && File(out(), "d/f").canRead())
    }

    @Test fun cancellationAborts() {
        try { extractor.extract(archive(Archives.E.FileE("a", byteArrayOf(1))), out(), isCancelled = { true }); fail() } catch (e: ExtractionException) { }
    }

    @Test fun progressReportsCompressedBytes() {
        val a = archive(Archives.E.FileE("big", ByteArray(2_000_000) { (it xor (it shr 3)).toByte() }))
        var last = 0L
        extractor.extract(a, out(), onBytesRead = { last = it })
        assertEquals(a.length(), last)
    }

    @Test fun elfAccepts() {
        val f = tmp.newFile().also { it.writeBytes(Archives.elf(183)) }
        assertEquals(ElfInspector.Result.Aarch64Executable, ElfInspector.inspect(f))
    }

    @Test fun elfRejectsOtherArchitecturesAndGarbage() {
        fun r(bytes: ByteArray) = ElfInspector.inspect(tmp.newFile().also { it.writeBytes(bytes) })
        assertTrue((r(Archives.elf(62)) as ElfInspector.Result.Incompatible).reason.contains("62"))
        assertTrue(r("#!/bin/sh\necho hi\n and some more padding".toByteArray()) is ElfInspector.Result.Incompatible)
        assertTrue(r(ByteArray(5)) is ElfInspector.Result.Incompatible)
        val elf32 = Archives.elf(183).also { it[4] = 1 }
        assertTrue(r(elf32) is ElfInspector.Result.Incompatible)
    }
}
