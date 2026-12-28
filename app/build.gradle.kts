import java.util.Properties
import java.io.FileInputStream

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.devtools.ksp")
}

android {
    namespace = "com.handmotion.ai"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.handmotion.ai"
        minSdk = 26
        targetSdk = 35
        versionCode = 4
        versionName = "1.2.1"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables { useSupportLibrary = true }

        // Phone ABIs only: drops emulator x86 libs (MediaPipe is large) so the APK
        // stays a real Android package that PackageManager can parse, and 32-bit
        // ARM phones are not marked incompatible.
        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a")
        }
    }

    // Release signing: uses a real keystore when KEYSTORE_FILE / KEYSTORE_PASSWORD /
    // KEY_ALIAS / KEY_PASSWORD are provided (local.properties or environment, e.g. CI
    // secrets). Otherwise falls back to the debug key so CI can produce an installable
    // APK out of the box. Replace with your own keystore before publishing.
    signingConfigs {
        create("release") {
            // Note: CI sets these env vars from secrets, which are EMPTY STRINGS when
            // the secret is not configured — so blank must be treated as "absent",
            // otherwise we would configure a signing block pointing at file("").
            fun env(name: String): String? = System.getenv(name)?.takeIf { it.isNotBlank() }
            val keystoreFile = env("KEYSTORE_FILE")
                ?: (rootProject.file("local.properties").takeIf { it.exists() }?.let {
                    Properties().apply { load(FileInputStream(it)) }
                        .getProperty("KEYSTORE_FILE")?.takeIf { p -> p.isNotBlank() }
                })
            if (keystoreFile != null) {
                storeFile = file(keystoreFile)
                storePassword = env("KEYSTORE_PASSWORD")
                keyAlias = env("KEY_ALIAS")
                keyPassword = env("KEY_PASSWORD")
            } else {
                initWith(getByName("debug"))
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            isDebuggable = false
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            applicationIdSuffix = ".debug"
            isDebuggable = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    buildFeatures { viewBinding = true }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "META-INF/DEPENDENCIES"
            excludes += "META-INF/INDEX.LIST"
        }
        // Uncompressed, 16 KB zip-aligned native libs (AGP 8.5.1+). Required on
        // Android 15 16 KB-page devices; compressed/legacy packaging made those
        // phones refuse the APK or fail to load MediaPipe.
        jniLibs {
            useLegacyPackaging = false
            pickFirsts += setOf("**/libc++_shared.so")
        }
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.recyclerview)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.lifecycle.service)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.fragment.ktx)
    implementation(libs.androidx.navigation.fragment.ktx)
    implementation(libs.androidx.navigation.ui.ktx)
    implementation(libs.kotlinx.coroutines.android)

    // Persistence: Room (gesture library) + DataStore (settings)
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)
    implementation(libs.androidx.datastore.preferences)

    // Camera + on-device hand landmark detection (MediaPipe, fully offline)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.mediapipe.tasks.vision)
}
