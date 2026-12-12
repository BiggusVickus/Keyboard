plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Release builds are signed with your own key (kept out of git): set TAALHULP_KEYSTORE to the .jks
// file and TAALHULP_KEYSTORE_PASSWORD to its password. Every build must use the same key, or
// Android refuses to install it over the previous one. Without them the debug key is used.
val releaseKeystore: String? = System.getenv("TAALHULP_KEYSTORE")?.takeIf { it.isNotBlank() }

android {
    namespace = "com.victorpiaskowski.taalhulp"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.victorpiaskowski.taalhulp"
        minSdk = 31
        targetSdk = 35
        // GitHub sets this to the run number, so each build counts as newer than the last.
        versionCode = (System.getenv("VERSION_CODE") ?: "1").toInt()
        versionName = "0.1.${System.getenv("VERSION_CODE") ?: "0"}"
    }

    signingConfigs {
        if (releaseKeystore != null) {
            create("release") {
                storeFile = file(releaseKeystore)
                storePassword = System.getenv("TAALHULP_KEYSTORE_PASSWORD")
                keyAlias = "taalhulp"
                keyPassword = System.getenv("TAALHULP_KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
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
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")

    testImplementation("junit:junit:4.13.2")
    // Android's own org.json only exists on the phone; the unit tests run on a normal JVM.
    testImplementation("org.json:json:20240303")
}
