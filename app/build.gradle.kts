plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "sk.videohovor.tv"
    compileSdk = 34

    defaultConfig {
        applicationId = "sk.videohovor.tv"
        minSdk = 26
        targetSdk = 34
        versionCode = 39
        versionName = "0.6.14"
        ndk {
            // arm64 (Shield) + 32-bit ARM (iné Android TV, EXT4). AEC3 predzostavené pre obe (scripts/build-aec3.sh).
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    ndkVersion = "27.2.12479018"
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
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
        buildConfig = true
    }
    // JVM testy logiky, ktorá popri tom loguje cez android.util.Log (DiagLog) — Log v testoch nič nerobí.
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // UVC kamera priamo cez USB (libuvc) — Apache-2.0
    implementation("com.herohan:UVCAndroid:1.0.13")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")

    // WebRTC (BSD) — prebuilt od GetStream, Apache-2.0
    implementation("io.getstream:stream-webrtc-android:1.3.10")
}
