plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "app.tanto.spike"
    compileSdk = 35
    defaultConfig {
        applicationId = "app.tanto.spike"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0-spike"
        // Pinned PRoot is built for arm64-v8a only (docs/PINNED_PROOT.md).
        ndk { abiFilters += "arm64-v8a" }
    }
    packaging {
        jniLibs {
            // libproot.so + loader are executables, not shared libraries:
            // they must be extracted to nativeLibraryDir to be exec-able
            // under W^X. Legacy packaging + extractNativeLibs=true does that.
            useLegacyPackaging = true
        }
    }
    signingConfigs {
        create("spike") {
            val ks = System.getenv("TANTO_KEYSTORE_PATH")
            if (ks != null) {
                storeFile = file(ks)
                storePassword = System.getenv("TANTO_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("TANTO_KEY_ALIAS")
                keyPassword = System.getenv("TANTO_KEY_PASSWORD")
            }
        }
    }
    buildTypes {
        debug {
            if (System.getenv("TANTO_KEYSTORE_PATH") != null) {
                signingConfig = signingConfigs.getByName("spike")
            }
        }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    testImplementation("junit:junit:4.13.2")
}
