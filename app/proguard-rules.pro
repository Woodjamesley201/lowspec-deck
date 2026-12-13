# Phase 1 has no reflection or JNI. Later phases add keep rules for JNI entry points here.
# commons-compress references optional codecs we do not ship.
-dontwarn org.apache.commons.compress.**
-dontwarn com.github.luben.zstd.**
-dontwarn org.brotli.dec.**
-dontwarn org.tukaani.xz.**
-dontwarn org.objectweb.asm.**
