plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.amz.browser"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.amz.browser"
        minSdk = 26
        targetSdk = 35
        versionCode = 20
        versionName = "2.0.0-rust.1"

        ndk {
            // Keep the same ABI set the old app shipped: phones, old phones, emulators.
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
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

    kotlinOptions {
        jvmTarget = "17"
    }

    // Rust builds libamz_core.so into app/src/main/jniLibs before Gradle runs
    // (see .github/workflows/build-apk.yml and rust/build-android.sh).
    sourceSets {
        getByName("main").jniLibs.srcDirs("src/main/jniLibs")
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.core:core-splashscreen:1.0.1")
    implementation("androidx.activity:activity-ktx:1.10.0")

    // Read the v1.0.16 DataStore once so bookmarks, history, tabs and settings
    // survive the upgrade to the Rust core.
    implementation("androidx.datastore:datastore-preferences:1.1.1")

    // Android System WebView enhancements: document-start scripts and darkening.
    implementation("androidx.webkit:webkit:1.12.1")

    // Proven segmented, resumable download engine.
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
