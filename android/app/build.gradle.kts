import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.devtools.ksp")
}

val keystoreProps = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}
fun signingValue(envKey: String, propKey: String): String? =
    System.getenv(envKey)?.takeIf { it.isNotBlank() }
        ?: keystoreProps.getProperty(propKey)?.takeIf { it.isNotBlank() }

val releaseStoreFile = signingValue("PS_KEYSTORE_PATH", "storeFile")?.let { file(it) }
val releaseStorePassword = signingValue("PS_KEYSTORE_PASSWORD", "storePassword")
val releaseKeyAlias = signingValue("PS_KEY_ALIAS", "keyAlias")
val releaseKeyPassword = signingValue("PS_KEY_PASSWORD", "keyPassword")
val hasReleaseSigning =
    releaseStoreFile != null && releaseStoreFile.exists() &&
        releaseStorePassword != null && releaseKeyAlias != null && releaseKeyPassword != null

android {
    namespace = "app.photonshare"
    compileSdk = 37

    defaultConfig {
        applicationId = "app.photonshare"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = releaseStoreFile
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        viewBinding = true
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    // Core AndroidX & Coroutines
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("androidx.activity:activity-ktx:1.11.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.4")
    implementation("com.google.android.material:material:1.13.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    // CameraX (Optical QR scanning & Turbo pairing QR)
    val cameraxVersion = "1.5.1"
    implementation("androidx.camera:camera-core:$cameraxVersion")
    implementation("androidx.camera:camera-camera2:$cameraxVersion")
    implementation("androidx.camera:camera-lifecycle:$cameraxVersion")
    implementation("androidx.camera:camera-view:$cameraxVersion")

    // ZXing-C++ Android reader (Apache-2.0) + ZXing core writer for crisp QR encoding
    implementation("io.github.zxing-cpp:android:3.2.2")
    implementation("com.google.zxing:core:3.5.3")

    // Room database for resumable session metadata & history
    val roomVersion = "2.8.5"
    implementation("androidx.room:room-runtime:$roomVersion")
    implementation("androidx.room:room-ktx:$roomVersion")
    ksp("androidx.room:room-compiler:$roomVersion")

    // RaptorQ RFC 6330 (Apache-2.0; review IETF RFC 6330 patent disclosures for commercial use)
    implementation("io.github.andreypfau:raptorq-kotlin-android:1.0.0")

    // Zstandard compression (BSD-2-Clause / BSD-3-Clause)
    implementation("com.github.luben:zstd-jni:1.5.7-2@aar")

    // Argon2id KDF (Bouncy Castle MIT-style license)
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")

    // WebRTC for Android <-> Web Turbo mode over local Wi-Fi (Apache-2.0)
    implementation("io.getstream:stream-webrtc-android:1.3.10")

    // Unit testing (including shared cross-platform vectors from spec/test-vectors.json)
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
}
