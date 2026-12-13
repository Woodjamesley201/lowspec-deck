package dev.lowspecdeck.runtime

import java.io.File

/** Minimal ELF header check used before any downloaded binary is marked executable. */
object ElfInspector {
    const val EM_AARCH64 = 183

    sealed interface Result {
        object Aarch64Executable : Result
        data class Incompatible(val reason: String) : Result
    }

    fun inspect(file: File): Result {
        val header = ByteArray(20)
        val read = try {
            file.inputStream().use { it.read(header) }
        } catch (e: java.io.IOException) {
            return Result.Incompatible("cannot read ${file.name}: ${e.message}")
        }
        if (read < 20) return Result.Incompatible("${file.name} is too short to be an ELF file")
        if (header[0] != 0x7F.toByte() || header[1] != 'E'.code.toByte() || header[2] != 'L'.code.toByte() || header[3] != 'F'.code.toByte()) {
            return Result.Incompatible("${file.name} is not an ELF file")
        }
        if (header[4].toInt() != 2) return Result.Incompatible("${file.name} is not 64-bit")
        if (header[5].toInt() != 1) return Result.Incompatible("${file.name} is not little-endian")
        val type = (header[16].toInt() and 0xFF) or ((header[17].toInt() and 0xFF) shl 8)
        if (type != 2 && type != 3) return Result.Incompatible("${file.name} is not an executable or PIE (e_type=$type)")
        val machine = (header[18].toInt() and 0xFF) or ((header[19].toInt() and 0xFF) shl 8)
        return if (machine == EM_AARCH64) Result.Aarch64Executable
        else Result.Incompatible("${file.name} targets e_machine=$machine, not AArch64 (183)")
    }
}
