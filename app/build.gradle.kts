plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.lucrezia.fotolocale"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.lucrezia.fotolocale"
        minSdk = 30
        ndk {
            // libVLC ships native codecs per ABI; modern phones are arm64.
            abiFilters.add("arm64-v8a")
        }          // Android 11+ (needed for MediaStore write/delete requests)
        targetSdk = 36       // Android 16
        versionCode = 11
        versionName = "1.4.5"
    }

    // One fixed key committed in the repo, shared with Specula. Every build
    // from any machine carries the same signature, so updates install in
    // place, and the two apps can grant each other signature-level access.
    signingConfigs {
        create("shared") {
            storeFile = file("shared-signing.keystore")
            storePassword = "REMOVED"
            keyAlias = "shared"
            keyPassword = "REMOVED"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("shared")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("shared")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.core:core-ktx:1.15.0")

    // All local-only libraries; the app declares no INTERNET permission.
    implementation("io.coil-kt:coil-compose:2.7.0")   // thumbnails (content:// URIs only)
    implementation("io.coil-kt:coil-video:2.7.0")
    implementation("org.videolan.android:libvlc-all:3.6.5")     // video frame thumbnails
    implementation("androidx.palette:palette-ktx:1.0.0") // on-device color extraction
    implementation("androidx.biometric:biometric:1.1.0") // fingerprint / device PIN
    implementation("androidx.exifinterface:exifinterface:1.3.7") // camera metadata for media info
}
