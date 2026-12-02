plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val abiFilterProp = (project.findProperty("abiFilter") as String?)?.trim()?.lowercase() ?: "arm64"
val versionCodeProp = (project.findProperty("appVersionCode") as String?)?.toIntOrNull() ?: 3
val releaseKeystorePath = System.getenv("TTS_KEYSTORE_PATH")
val releaseKeystorePassword = System.getenv("TTS_KEYSTORE_PASSWORD")
val releaseKeyAlias = System.getenv("TTS_KEY_ALIAS")
val releaseKeyPassword = System.getenv("TTS_KEY_PASSWORD")

android {
    namespace = "com.liweimin.ttsreader"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.liweimin.ttsreader"
        minSdk = 26
        targetSdk = 35
        versionCode = versionCodeProp
        versionName = "0.2.1"

        vectorDrawables {
            useSupportLibrary = true
        }

        ndk {
            when (abiFilterProp) {
                "arm64" -> abiFilters += listOf("arm64-v8a")
                "x86_64" -> abiFilters += listOf("x86_64")
                "phone" -> abiFilters += listOf("arm64-v8a", "armeabi-v7a")
                "all" -> abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
                else -> abiFilters += listOf("arm64-v8a")
            }
        }
    }

    signingConfigs {
        if (
            !releaseKeystorePath.isNullOrBlank() &&
            file(releaseKeystorePath).exists() &&
            !releaseKeystorePassword.isNullOrBlank() &&
            !releaseKeyAlias.isNullOrBlank() &&
            !releaseKeyPassword.isNullOrBlank()
        ) {
            create("releaseFixed") {
                storeFile = file(releaseKeystorePath)
                storePassword = releaseKeystorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.findByName("releaseFixed")
                ?: signingConfigs.getByName("debug")
        }
        debug {
            applicationIdSuffix = ""
            versionNameSuffix = ""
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

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.activity:activity-compose:1.9.3")

    implementation(platform("androidx.compose:compose-bom:2024.10.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    implementation("androidx.datastore:datastore-preferences:1.1.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // Offline Chinese + English OCR (bundled, works without GMS)
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")

    testImplementation("junit:junit:4.13.2")
}
