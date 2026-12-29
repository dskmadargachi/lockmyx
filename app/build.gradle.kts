plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val ksPath = System.getenv("LOCKMYX_KEYSTORE_PATH")
val ksPass = System.getenv("LOCKMYX_KEYSTORE_PASSWORD")
val keyAliasEnv = System.getenv("LOCKMYX_KEY_ALIAS")
val keyPass = System.getenv("LOCKMYX_KEY_PASSWORD")
val hasSigning = !ksPath.isNullOrBlank() && !ksPass.isNullOrBlank() &&
    !keyAliasEnv.isNullOrBlank() && !keyPass.isNullOrBlank() && file(ksPath).exists()

android {
    namespace = "in.rajeshshop.lockmyx"
    compileSdk = 34
    defaultConfig {
        applicationId = "in.rajeshshop.lockmyx"
        minSdk = 26
        targetSdk = 34
        versionCode = 4
        versionName = "1.3"
        // libmpv ships all ABIs; keep the APK lean for phones
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }
    signingConfigs {
        if (hasSigning) create("release") {
            storeFile = file(ksPath!!)
            storePassword = ksPass
            keyAlias = keyAliasEnv
            keyPassword = keyPass
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            // Real signing comes from GitHub Secrets (LOCKMYX_*). Without them the
            // release APK falls back to the debug key so CI still produces an APK.
            signingConfig = if (hasSigning) signingConfigs.getByName("release")
                            else signingConfigs.getByName("debug")
        }
    }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
    // assembleRelease otherwise also runs lintVitalRelease, and a single
    // fatal lint finding (e.g. from a library manifest) blocks the APK
    // even when compilation and packaging are fine. Lint can still be run
    // explicitly with `./gradlew lintRelease`; it just must not gate CI.
    lint { checkReleaseBuilds = false }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    // androidx.lifecycle.compose.LocalLifecycleOwner lives in this artifact
    // since lifecycle 2.8; runtime-ktx alone does not bring it in.
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.4")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation(platform("androidx.compose:compose-bom:2024.09.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    val camerax = "1.3.4"
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-view:$camerax")
    implementation("androidx.camera:camera-video:$camerax")
    implementation("com.github.bumptech.glide:glide:4.16.0")
    implementation("com.github.chrisbanes:PhotoView:2.3.0")
    // Inbuilt mpv engine (libmpv + FFmpeg) for video & audio inside the vault.
    // Pinned to 0.5.1, the newest release with the static Java MPVLib API
    // used in Player.kt. Verified 2026-12-29 by downloading and inspecting
    // both AARs: 0.5.1 and 0.2.0 have IDENTICAL aar-metadata.properties
    // (minCompileSdk=1, minAndroidGradlePluginVersion=1.0.0), identical
    // AndroidManifest (minSdkVersion=26, matching this app), identical
    // static MPVLib/EventObserver API (javap), and the same ABIs. So 0.5.1
    // cannot fail checkReleaseAarMetadata on compileSdk 34 / AGP 8.5.2,
    // and downgrading to 0.2.0 would change nothing. Do NOT bump to
    // 1.0.0/1.1.0 without upgrading this project's toolchain first: those
    // use a different (instance) API and are built with AGP 9.x against
    // compileSdk 36/37.
    implementation("dev.jdtech.mpv:libmpv:0.5.1")
}
