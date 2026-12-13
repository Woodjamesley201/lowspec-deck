package dev.lowspecdeck.hardware

import dev.lowspecdeck.model.GpuIdentity
import dev.lowspecdeck.model.GpuVendor
import dev.lowspecdeck.model.KernelVersion
import dev.lowspecdeck.model.Provenance
import dev.lowspecdeck.model.SocVendor

object GpuClassifier {
    private val xclipse = Regex("""xclipse\s*(\d+)""")
    private val adreno = Regex("""adreno[^\d]*(\d{3})""")
    private val mali = Regex("""mali[-\s]*([a-z]?\d+)""")

    /**
     * Classifies from GLES strings. Renderer text is authoritative; the vendor string is only a
     * fallback and is marked INFERRED. Anything unrecognized stays UNKNOWN, never a best guess.
     */
    fun classify(renderer: String, glVendor: String, glVersion: String): GpuIdentity {
        val r = renderer.lowercase()
        val v = glVendor.lowercase()

        fun id(vendor: GpuVendor, number: Int?, provenance: Provenance) =
            GpuIdentity(vendor, renderer, glVendor, glVersion, number, renderer.trim(), provenance)

        xclipse.find(r)?.let { return id(GpuVendor.XCLIPSE, it.groupValues[1].toIntOrNull(), Provenance.DETECTED) }
        if ("xclipse" in r) return id(GpuVendor.XCLIPSE, null, Provenance.DETECTED)
        if ("adreno" in r) return id(GpuVendor.ADRENO, adreno.find(r)?.groupValues?.get(1)?.toIntOrNull(), Provenance.DETECTED)
        if ("mali" in r) return id(GpuVendor.MALI, mali.find(r)?.groupValues?.get(1)?.filter(Char::isDigit)?.toIntOrNull(), Provenance.DETECTED)
        if ("powervr" in r || "imagination" in r) return id(GpuVendor.POWERVR, null, Provenance.DETECTED)

        // Vendor-string fallback (renderer did not name the family).
        return when {
            "qualcomm" in v -> id(GpuVendor.ADRENO, null, Provenance.INFERRED)
            v == "arm" || v.startsWith("arm ") -> id(GpuVendor.MALI, null, Provenance.INFERRED)
            "imagination" in v -> id(GpuVendor.POWERVR, null, Provenance.INFERRED)
            else -> id(GpuVendor.UNKNOWN, null, Provenance.INFERRED)
        }
    }
}

object SocClassifier {
    /** Returns the vendor and whether it came from an explicit field (DETECTED) or board-name rules (INFERRED). */
    fun classify(info: BuildInfo): Pair<SocVendor, Provenance> {
        fromManufacturer(info.socManufacturer)?.let { return it to Provenance.DETECTED }
        val haystack = listOf(info.hardware, info.board).joinToString(" ").lowercase()
        val vendor = when {
            Regex("""\b(qcom|msm\d+|sdm\d+|sm\d{4}|apq\d+|sdx\d+)\b""").containsMatchIn(haystack) -> SocVendor.QUALCOMM
            Regex("""\b(mt\d{3,4}\w*|mediatek)\b""").containsMatchIn(haystack) -> SocVendor.MEDIATEK
            Regex("""(exynos|\bs5e\d+|universal\d{4})""").containsMatchIn(haystack) -> SocVendor.SAMSUNG_EXYNOS
            Regex("""\b(gs\d{3}|tensor|zuma)\b""").containsMatchIn(haystack) -> SocVendor.GOOGLE_TENSOR
            Regex("""(unisoc|sprd|\bums\d+|\bsc\d{4})""").containsMatchIn(haystack) -> SocVendor.UNISOC
            Regex("""(kirin|\bhi\d{4})""").containsMatchIn(haystack) -> SocVendor.HISILICON
            else -> SocVendor.UNKNOWN
        }
        return vendor to Provenance.INFERRED
    }

    private fun fromManufacturer(m: String?): SocVendor? {
        val s = m?.lowercase()?.trim() ?: return null
        return when {
            s.isEmpty() || s == "unknown" -> null
            "qti" in s || "qualcomm" in s -> SocVendor.QUALCOMM
            "mediatek" in s -> SocVendor.MEDIATEK
            "samsung" in s -> SocVendor.SAMSUNG_EXYNOS
            "google" in s -> SocVendor.GOOGLE_TENSOR
            "unisoc" in s || "spreadtrum" in s -> SocVendor.UNISOC
            "hisilicon" in s || "huawei" in s -> SocVendor.HISILICON
            else -> null
        }
    }
}

object KernelVersionParser {
    private val pattern = Regex("""^(\d+)\.(\d+)(?:\.(\d+))?""")

    fun parse(release: String): KernelVersion? {
        val m = pattern.find(release.trim()) ?: return null
        return KernelVersion(
            m.groupValues[1].toInt(),
            m.groupValues[2].toInt(),
            m.groupValues[3].toIntOrNull() ?: 0,
            release.trim(),
        )
    }
}
