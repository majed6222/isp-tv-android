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
        versionCode = 67
        versionName = "2.43.5"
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
    // Tests only, not inside the app.
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
