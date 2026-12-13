plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.lowspecdeck"
    compileSdk = 34

    defaultConfig {
        applicationId = "dev.lowspecdeck"
        minSdk = 29

        // ARCHITECTURAL DECISION: targetSdk = 28 on purpose.
        // Android 10+ (API 29) forbids execve() of files located in an app's writable
        // data directory for apps that target API 29 or higher. The PRoot-based runtime
        // (Phase 2) must execute binaries it extracts into app-private storage, which is
        // only permitted for apps targeting API 28 or lower (the approach Termux uses).
        // Consequence: this app cannot be published on Google Play. Distribute through
        // GitHub Releases / F-Droid. See README "Why targetSdk 28".
        targetSdk = 28

        versionCode = 7
        versionName = "0.3.4-steam-slice"

        // Box64, FEX-Emu and Wine builds for Android only target 64-bit ARM.
        ndk { abiFilters += "arm64-v8a" }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
        allWarningsAsErrors = false
    }

    buildFeatures { compose = true }
    composeOptions { kotlinCompilerExtensionVersion = "1.5.14" }

    lint {
        // Targeting API 28 is deliberate (see above); do not fail the build on it.
        abortOnError = false
        disable += setOf("ExpiredTargetSdkVersion", "OldTargetApi")
    }

    testOptions {
        unitTests.isReturnDefaultValues = false
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.apache.commons:commons-compress:1.26.2")

    val composeBom = platform("androidx.compose:compose-bom:2024.06.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    debugImplementation("androidx.compose.ui:ui-tooling")

    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
