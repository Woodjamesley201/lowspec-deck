package dev.lowspecdeck.runtime

import java.io.File
import java.io.InputStream
import java.security.MessageDigest

object Sha256 {
    private val HEX64 = Regex("^[0-9a-fA-F]{64}$")

    fun isValidHex(s: String) = HEX64.matches(s)

    fun of(file: File): String = file.inputStream().use { of(it) }

    fun of(input: InputStream): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun of(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
