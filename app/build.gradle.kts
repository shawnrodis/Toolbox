plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.shawnrodis.toolbox"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.shawnrodis.toolbox"
        minSdk = 26
        targetSdk = 35
        // versionCode scheme from the v1.3.22 ABI-split patch:
        // base*10 + ABI offset (universal +0, arm64 split +1), the
        // same scheme PhotoCraft Express uses, so a split install
        // can always upgrade to the next universal and vice versa.
        // The pre-split universal was 40; 400 installs over it.
        versionCode = 400
        versionName = "1.3.22"

        // ONNX Runtime ships native libraries for four ABIs. The app ships
        // to physical phones/tablets only, so x86/x86_64 (emulator-only,
        // ~half the runtime's .so weight) are filtered out. The only other
        // native libraries in the app are two kilobyte-scale androidx
        // helpers (graphics.path, datastore_shared_counter) that ship the
        // same two ABIs, so nothing else needs the dropped ones.
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }
    }

    // Release signing (2026-10-31): CI builds sign with ONE dedicated
    // key, not a per-runner debug key — otherwise every Actions build
    // signs differently and Android refuses install-over updates
    // (v1.3.12 and v1.3.13 both hit this). The keystore and passwords
    // live only in GitHub secrets (ANDROID_KEYSTORE_BASE64,
    // ANDROID_KEYSTORE_PASSWORD, ANDROID_KEY_ALIAS,
    // ANDROID_KEY_PASSWORD) and in a backup copy outside this repo;
    // they are never committed here. A local release build without
    // those env vars is left unsigned (Gradle will fail it), while
    // debug builds are unaffected.
    val releaseKeystoreFile = System.getenv("ANDROID_KEYSTORE_FILE")
    signingConfigs {
        create("release") {
            if (releaseKeystoreFile != null) {
                storeFile = file(releaseKeystoreFile)
                storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("ANDROID_KEY_ALIAS") ?: "toolbox"
                keyPassword = System.getenv("ANDROID_KEY_PASSWORD")
            }
        }
    }

    // ABI split (v1.3.22 patch): arm64 phones download a split
    // without the armeabi-v7a ONNX Runtime libraries. apkanalyzer
    // on the pre-split v1.3.22 APK: lib/armeabi-v7a is 19.6 MB of
    // the 61.8 MB universal (libonnxruntime.so alone 19.5 MB,
    // stored uncompressed), so the arm64 split is ~42 MB. The
    // universal APK is still built and published under the exact
    // name older updaters expect, so existing installs update
    // normally; patched updaters prefer the split on arm64.
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a")
            isUniversalApk = true
        }
    }

    buildTypes {
        release {
            if (releaseKeystoreFile != null) {
                signingConfig = signingConfigs.getByName("release")
            }
            // R8 shrink + obfuscate (the extended material icon set
            // and PdfBox make the unshrunk dex tens of MB). Keep
            // rules for the JNI/reflection surfaces (ONNX Runtime,
            // PdfBox, the WorkManager worker whose class name is
            // stored in WorkManager's database) live in
            // proguard-rules.pro; the app code itself uses no
            // reflection or name-based serialization (org.json with
            // manual keys, string nav routes), so it needs no keeps
            // beyond the worker.
            isMinifyEnabled = true
            isShrinkResources = true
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
    buildFeatures {
        compose = true
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            // BouncyCastle (riding in with PdfBox) ships 4.1 MB of
            // post-quantum parameter files (Picnic/SIKE) as plain
            // resources. Nothing in PDF Tools signs or verifies
            // with those algorithms — PdfBox only needs BC for
            // encrypted/signed PDF plumbing — and R8 already drops
            // the PQC classes themselves, so the parameter files
            // are dead weight (patched 2026-12-31, ~4.1 MB off
            // every APK). The CMap/font resources under
            // assets/com/tom_roush stay: CJK PDFs need them.
            excludes += "org/bouncycastle/pqc/**"
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.09.00")

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("androidx.activity:activity-compose:1.9.2")

    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    // Parity pass: extended icon set for the source's Font Awesome tool icons
    // (globe, gas pump, plane, PDF, sticky note, ... drawn equivalents).
    implementation("androidx.compose.material:material-icons-extended")

    // Navigation shell
    implementation("androidx.navigation:navigation-compose:2.7.7")

    // Native replacement for localStorage / simple key-value persistence
    implementation("androidx.datastore:datastore-preferences:1.1.1")

    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    // Phase 3 — PDF engine: PdfBox-Android (tom-roush port of Apache PDFBox).
    // Chosen over iText (licence) and PdfDocument alone (cannot merge/split/
    // rotate/copy pages or add invisible OCR text layers). Rendering for
    // previews / PDF-to-images uses the framework PdfRenderer.
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")

    // Offline OCR: PaddleOCR (PP-OCRv6 tiny) over ONNX Runtime — the same
    // models the web edition loads via ppu-paddle-ocr, shipped as assets
    // under app/src/main/assets/ocr/ (see assets/ocr/NOTICE). Pinned to
    // 1.26.0 to match the web edition's onnxruntime-web 1.26.0.
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.26.0")

    // Phase 3 — Sync background scheduling (WorkManager; 15-min periodic
    // floor is an Android platform limit, see SyncEngine).
    implementation("androidx.work:work-runtime-ktx:2.9.0")

    // Phase 3 — EXIF orientation for Square Pic photo loading.
    implementation("androidx.exifinterface:exifinterface:1.3.7")

    // Delta updates: bzip2 streams inside BSDIFF40 patches.
    // R8 shrinks this to the bzip2 classes actually used.
    implementation("org.apache.commons:commons-compress:1.26.2")

    // Local unit tests only (never packaged): SkyFlight parser verification.
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

// Arm64 split gets versionCode 401 (see scheme above).
@Suppress("DEPRECATION")
android.applicationVariants.all {
    outputs.all {
        val abi = filters.find { it.filterType == "ABI" }?.identifier
        if (abi == "arm64-v8a") {
            (this as com.android.build.gradle.internal.api.ApkVariantOutputImpl)
                .versionCodeOverride = 401
        }
    }
}
