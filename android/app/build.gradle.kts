import java.io.ByteArrayOutputStream
import java.net.URI
import java.security.MessageDigest
import java.util.HexFormat

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val abiFilterProp = (project.findProperty("abiFilter") as String?)?.trim()?.lowercase() ?: "arm64"
val releaseKeystorePath = System.getenv("TTS_KEYSTORE_PATH")
val releaseKeystorePassword = System.getenv("TTS_KEYSTORE_PASSWORD")
val releaseKeyAlias = System.getenv("TTS_KEY_ALIAS")
val releaseKeyPassword = System.getenv("TTS_KEY_PASSWORD")
val ocrEngine = providers.gradleProperty("ocrEngine").orElse("paddle").get()
require(ocrEngine in setOf("mlkit", "paddle")) { "ocrEngine must be mlkit or paddle" }
val usePaddle = ocrEngine == "paddle"
val versionCodeProp = (project.findProperty("appVersionCode") as String?)?.toIntOrNull()
    ?: if (usePaddle) 5 else 3
val paddleAssets = layout.buildDirectory.dir("generated/paddleAssets")

android {
    namespace = "com.liweimin.ttsreader"
    compileSdk = 35

    defaultConfig {
        applicationId = if (usePaddle) "com.liweimin.ttsreader.paddle" else "com.liweimin.ttsreader"
        minSdk = 26
        targetSdk = 35
        versionCode = versionCodeProp
        versionName = if (usePaddle) "0.2.3-paddle" else "0.2.1"
        buildConfigField("boolean", "PADDLE_OCR", usePaddle.toString())
        manifestPlaceholders["ttsAppLabel"] = if (usePaddle) "@string/app_name_paddle" else "@string/app_name"
        manifestPlaceholders["ttsAccessibilityLabel"] =
            if (usePaddle) "@string/paddle_accessibility_label" else "@string/accessibility_service_label"
        manifestPlaceholders["ttsAccessibilityConfig"] =
            if (usePaddle) "@xml/accessibility_service_paddle_config" else "@xml/accessibility_service_config"
        manifestPlaceholders["ttsOcrTileLabel"] =
            if (usePaddle) "@string/paddle_tile_region_ocr" else "@string/tile_region_ocr"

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

    sourceSets.getByName("main") {
        java.srcDir("src/$ocrEngine/java")
        if (usePaddle) {
            res.srcDir("src/paddle/res")
            assets.srcDir("src/paddle/assets")
            assets.srcDir(paddleAssets)
        }
    }
    if (usePaddle) sourceSets.getByName("test").java.srcDir("src/testPaddle/java")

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

if (usePaddle) {
    data class Asset(
        val fileName: String,
        val cacheName: String,
        val url: String,
        val sha256: String,
        val packagedSha256: String = sha256,
    )
    val assets = listOf(
        Asset(
            "det.onnx", "det.onnx",
            "https://huggingface.co/PaddlePaddle/PP-OCRv5_mobile_det_onnx/resolve/e6f4fa8/inference.onnx",
            "a431985659dc921974177a95adcfbb90fd9e51989a5e04d70d0b75f597b6e61d",
        ),
        Asset(
            "rec.onnx", "rec.onnx",
            "https://huggingface.co/PaddlePaddle/PP-OCRv5_mobile_rec_onnx/resolve/ed152b8/inference.onnx",
            "da72dc72ca4dc220df0dfde68c1dedc31c58d3e76a25871122e5056227d50092",
            "04e70e5990d41918eaedb86ab97508f51e3dec910e8f07091d438b11639c3efe",
        ),
        Asset(
            "dict.txt", "dict-source.txt",
            "https://raw.githubusercontent.com/PaddlePaddle/PaddleOCR/release/3.0/ppocr/utils/dict/ppocrv5_dict.txt",
            "d1979e9f794c464c0d2e0b70a7fe14dd978e9dc644c0e71f14158cdf8342af1b",
        ),
    )
    val assetCache = providers.gradleProperty("paddleAssetCache").orNull?.let(::file)
    val offline = gradle.startParameter.isOffline
    val preparePaddleAssets = tasks.register("preparePaddleOcrAssets") {
        inputs.property("sources", assets.map { "${it.url} ${it.sha256} ${it.packagedSha256}" })
        outputs.dir(paddleAssets)
        doLast {
            val target = paddleAssets.get().dir("paddleocr").asFile.apply { mkdirs() }
            fun ByteArray.sha256() = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(this))
            fun File.matchesDigest(expected: String) = isFile && readBytes().sha256() == expected
            for (asset in assets) {
                val output = target.resolve(asset.fileName)
                if (output.matchesDigest(asset.packagedSha256)) continue

                val staged = assetCache?.resolve(asset.cacheName)
                val temporary = target.resolve("${asset.fileName}.part")
                try {
                    if (staged != null) {
                        check(staged.matchesDigest(asset.sha256)) { "Missing or invalid Paddle asset: $staged" }
                        staged.copyTo(temporary, overwrite = true)
                    } else {
                        check(!offline) { "Paddle assets are missing. Set -PpaddleAssetCache or build once online." }
                        val connection = URI.create(asset.url).toURL().openConnection().apply {
                            connectTimeout = 20_000
                            readTimeout = 60_000
                        }
                        connection.getInputStream().use { input ->
                            temporary.outputStream().use { input.copyTo(it) }
                        }
                    }
                    val original = temporary.readBytes()
                    check(original.sha256() == asset.sha256) { "Paddle asset checksum mismatch: ${asset.fileName}" }
                    val packaged = if (asset.fileName == "rec.onnx") addPaddleRecognitionArgMax(original) else original
                    check(packaged.sha256() == asset.packagedSha256) { "Unexpected packaged Paddle asset: ${asset.fileName}" }
                    output.writeBytes(packaged)
                } finally {
                    temporary.delete()
                }
            }
        }
    }
    tasks.named("preBuild") { dependsOn(preparePaddleAssets) }
}

// The pinned upstream ONNX file is checked before applying this patch. Replace the
// scores output with ArgMax(axis=2, keepdims=0) and its int64 output declaration.
// The new graph length and offsets refer to this exact upstream revision.
fun addPaddleRecognitionArgMax(model: ByteArray): ByteArray {
    val hex = HexFormat.of()
    val graphLengthOffset = 3
    val graphLengthSize = 4
    val outputOffset = 16_534_702
    val oldOutputSize = 74
    val argMaxNodeAndOutput = hex.parseHex(
        "0a520a0c66657463685f6e616d655f30120a7474735f746f6b656e731a107474735f73656c6563745f" +
            "746f6b656e22064172674d61782a0b0a04617869731802a001022a0f0a086b65657064696d731800" +
            "a00102622e0a0a7474735f746f6b656e7312200a1e0807121a0a0c120a62617463685f73697a650a" +
            "0a120873657175656e6365",
    )
    val middleOffset = graphLengthOffset + graphLengthSize
    val endOffset = outputOffset + oldOutputSize
    return ByteArrayOutputStream(model.size - oldOutputSize + argMaxNodeAndOutput.size).apply {
        write(model, 0, graphLengthOffset)
        write(hex.parseHex("ab9af107"))
        write(model, middleOffset, outputOffset - middleOffset)
        write(argMaxNodeAndOutput)
        write(model, endOffset, model.size - endOffset)
    }.toByteArray()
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

    if (usePaddle) {
        val localRuntime = providers.gradleProperty("paddleRuntimeAar").orNull
        if (localRuntime != null) implementation(files(localRuntime))
        else implementation("com.microsoft.onnxruntime:onnxruntime-android:1.22.0")
    } else {
        implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
    }

    testImplementation("junit:junit:4.13.2")
}
