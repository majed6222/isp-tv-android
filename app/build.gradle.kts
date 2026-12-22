plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.isptv.launcher"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.isptv.launcher"
        minSdk = 23
        targetSdk = 35
        versionCode = 80
        versionName = "2.50.2"
    }

    // Native libraries are kept compressed in the APK (VLC's are about 40 MB each uncompressed: 2.50's APK was
    // 92 MB). Android unpacks them at install, which takes some more space on the device but halves the download.
    packaging {
        jniLibs { useLegacyPackaging = true }
    }

    signingConfigs {
        create("release") {
            // The key comes from GitHub Secrets. It is never stored in the repository.
            val keystorePath = System.getenv("KEYSTORE_FILE")
            if (keystorePath != null) {
                storeFile = file(keystorePath)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = "isptv"
                keyPassword = System.getenv("KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        getByName("release") {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = false
            // Phones and TV boxes are ARM: the release APK carries only ARM native code (VLC is large).
            // Debug builds keep every kind, for the x86 emulators of the stress test.
            // -PonlyAbi=arm64-v8a (or armeabi-v7a) builds the smaller APK for one kind of device; the release
            // workflow makes both and the two-kind APK, and the updater picks the one that fits the device.
            val onlyAbi = project.findProperty("onlyAbi") as String?
            ndk { abiFilters += if (onlyAbi != null) listOf(onlyAbi) else listOf("arm64-v8a", "armeabi-v7a") }
        }
    }

    lint {
        checkReleaseBuilds = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    // Unit tests run on the computer (gradle testDebugUnitTest), not on a phone.
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    // The phone's or TV's own video player, for BDIX live servers.
    implementation("androidx.media3:media3-exoplayer:1.5.0")
    implementation("androidx.media3:media3-exoplayer-hls:1.5.0")
    // DASH (.mpd) streams; locked (DRM) ones are left out of the lists.
    implementation("androidx.media3:media3-exoplayer-dash:1.5.0")
    // QR codes for sending a playlist link from a phone to the TV (Apache 2.0).
    implementation("com.google.zxing:core:3.5.3")
    // FFmpeg audio decoders (AC3, E-AC3 …), used only when the device cannot play a sound format itself.
    implementation("org.jellyfin.media3:media3-ffmpeg-decoder:1.5.0+1")
    // VLC's player (LGPL 2.1), only for streams whose picture the device's own decoders cannot draw
    // (interlaced 1080i sports and foreign channels on some phones). The FFmpeg video path tried in
    // 2.43.9–2.49 never worked: the jellyfin library has no video decoding and Media3's
    // ExperimentalFfmpegVideoRenderer is an unfinished stub (androidx/media 1.11.2, PR #1591 not merged).
    implementation("org.videolan.android:libvlc-all:3.6.0")
    // Tests only, not inside the app.
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
