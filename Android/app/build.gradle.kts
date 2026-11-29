plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    // Add the Compose Compiler plugin required for Kotlin 2.0+
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.example.seamless"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.seamless"
        // Android 5.0+. (Was 26 / Android 8.0, which locked out older phones.)
        minSdk = 21
        targetSdk = 34
        versionCode = 3
        versionName = "1.0.2"
    }

    // The release APK used to be built UNSIGNED (no signingConfig), and Android refuses
    // to install unsigned APKs. Sign with the CI keystore when it is provided, otherwise
    // fall back to the debug key so the APK is always installable.
    val releaseKeystore = file("release.keystore")
    val hasReleaseKey = releaseKeystore.exists() && releaseKeystore.length() > 0 &&
        !System.getenv("SIGNING_STORE_PASSWORD").isNullOrEmpty()

    signingConfigs {
        if (hasReleaseKey) {
            create("release") {
                storeFile = releaseKeystore
                storePassword = System.getenv("SIGNING_STORE_PASSWORD")
                keyAlias = System.getenv("SIGNING_KEY_ALIAS")
                keyPassword = System.getenv("SIGNING_KEY_PASSWORD")
                enableV1Signing = true // needed for Android 5/6
                enableV2Signing = true
            }
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = if (hasReleaseKey) signingConfigs.getByName("release") else signingConfigs.getByName("debug")
        }
    }

    buildFeatures {
        compose = true
    }
    // 1. Tell the Java Compiler to use Java 17
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // 2. Tell the Kotlin Compiler to use Java 17
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.6.2")
    implementation("androidx.activity:activity-compose:1.8.0")

    // Compose BOM (Bill of Materials) to manage library versions
    implementation(platform("androidx.compose:compose-bom:2024.02.00")) // Updated to a newer BOM
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")

    // Navigation and Coroutines
    implementation("androidx.navigation:navigation-compose:2.7.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")

    testImplementation("junit:junit:4.13.2")
}