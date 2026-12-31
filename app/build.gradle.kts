import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

val localKeystoreProps = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}

fun signingProp(envName: String, propName: String): String? =
    System.getenv(envName)?.takeIf { it.isNotBlank() }
        ?: localKeystoreProps.getProperty(propName)?.takeIf { it.isNotBlank() }

android {
    namespace = "com.drift.recorder"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.drift.recorder" // Lock permanently before v1.0.0 release
        minSdk = 29
        targetSdk = 35
        versionCode = System.getenv("VERSION_CODE")?.toIntOrNull() ?: 600
        versionName = System.getenv("VERSION_NAME")?.takeIf { it.isNotBlank() } ?: "0.6.0"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    val releaseKeystorePath = signingProp("KEYSTORE_PATH", "storeFile")

    signingConfigs {
        create("release") {
            if (releaseKeystorePath != null) {
                storeFile = file(releaseKeystorePath)
                storePassword = signingProp("KEYSTORE_PASSWORD", "storePassword")
                keyAlias = signingProp("KEY_ALIAS", "keyAlias")
                keyPassword = signingProp("KEY_PASSWORD", "keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            if (releaseKeystorePath != null) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (releaseKeystorePath != null) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    androidResources {
        noCompress += listOf("onnx", "ort", "txt", "bin")
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2025.05.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.1")

    // Native Google Account & Google Drive OAuth authorization
    implementation("com.google.android.gms:play-services-auth:22.0.0")

    // Charging-triggered background transcription queue
    implementation("androidx.work:work-runtime-ktx:2.10.1")

    // Local English Speech-to-Text (Moonshine v2 Base), Silero VAD & NeMo SpeakerNet
    implementation("com.github.k2-fsa.sherpa-onnx:sherpa-onnx:v2.0.1")

    // On-device LLM inference for coherent meeting summaries & action items (LiteRT-LM)
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.20.1")

    // Hardware-backed Encryption (replaces deprecated androidx.security:security-crypto)
    implementation("com.google.crypto.tink:tink-android:1.16.0")

    // Local Searchable Database
    val roomVersion = "2.7.1"
    implementation("androidx.room:room-runtime:$roomVersion")
    implementation("androidx.room:room-ktx:$roomVersion")
    ksp("androidx.room:room-compiler:$roomVersion")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
