// Root build file. Plugin versions are declared once here and applied in modules.
// Compatibility matrix (all officially paired):
//   Gradle 8.7  <-> AGP 8.5.2  <-> Kotlin 1.9.24  <-> Compose compiler 1.5.14 (requires Kotlin 1.9.24)
plugins {
    id("com.android.application") version "8.5.2" apply false
    id("org.jetbrains.kotlin.android") version "1.9.24" apply false
}
