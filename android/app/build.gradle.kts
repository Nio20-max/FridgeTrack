plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// AGP 8.11 embeds an encrypted "SDK dependency info" blob (APK signing-block ID
// 0x504b4453) into signed APKs by default. Its Tink hybrid encryption uses an
// ephemeral random key on every run, so two clean builds of identical sources
// produce different APK SHA-256 hashes even though every ZIP entry is identical.
// Replace the generator task's action with a deterministic empty payload.
// (The official switch is Gradle property `android.includeDependencyInfoInApks=false`,
// which AGP reads via ProviderFactory.gradleProperty and cannot be set from this
// build script.)
afterEvaluate {
    tasks.named("sdkReleaseDependencyData") {
        actions.clear()
        doLast {
            outputs.files.forEach { it.writeBytes(ByteArray(0)) }
        }
    }
}

android {
    namespace = "de.fridgetrack.app"
    compileSdk = 35
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "de.fridgetrack.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 6
        versionName = "2.5.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        create("release") {
            val keystorePath = System.getenv("FRIDGETRACK_KEYSTORE")
                ?: "/etc/nixos/secrets/fridgetrack-release.keystore"
            storeFile = file(keystorePath)
            storePassword = System.getenv("FRIDGETRACK_KEYSTORE_PASSWORD")
            keyAlias = System.getenv("FRIDGETRACK_KEY_ALIAS")?.takeIf { it.isNotBlank() } ?: "fridgetrack"
            keyPassword = System.getenv("FRIDGETRACK_KEY_PASSWORD")
            enableV1Signing = false
            enableV2Signing = true
            enableV3Signing = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // F-Droid builds unsigned release APKs with ./gradlew assembleRelease and no
            // maintainer secrets. Attach the release signing config only when signing is
            // explicitly requested (release.yml/ci exports FRIDGETRACK_KEYSTORE).
            val wantsSignedRelease = System.getenv("FRIDGETRACK_KEYSTORE") != null ||
                project.findProperty("fridgetrack.signRelease") == "true"
            if (wantsSignedRelease) {
                signingConfig = signingConfigs.getByName("release")
            }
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

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

fun requiredReleaseSigningEnv(name: String): String =
    System.getenv(name)?.takeIf { it.isNotBlank() }
        ?: throw GradleException("Missing required release-signing environment variable: $name")

gradle.taskGraph.whenReady {
    // Fail closed only when release signing was requested. Unsigned F-Droid builds
    // (assembleRelease without FRIDGETRACK_KEYSTORE) must succeed without secrets.
    val wantsSignedRelease = System.getenv("FRIDGETRACK_KEYSTORE") != null ||
        project.findProperty("fridgetrack.signRelease") == "true"
    val wantsRelease = wantsSignedRelease && allTasks.any { task ->
        task.project == project && task.name.contains("Release", ignoreCase = true)
    }
    if (wantsRelease) {
        val keystorePath = System.getenv("FRIDGETRACK_KEYSTORE")
            ?: "/etc/nixos/secrets/fridgetrack-release.keystore"
        val keystore = file(keystorePath)
        if (!keystore.isFile) {
            throw GradleException("Release keystore not found at ${keystore.absolutePath} (set FRIDGETRACK_KEYSTORE)")
        }
        requiredReleaseSigningEnv("FRIDGETRACK_KEYSTORE_PASSWORD")
        requiredReleaseSigningEnv("FRIDGETRACK_KEY_PASSWORD")
        val alias = System.getenv("FRIDGETRACK_KEY_ALIAS")
        if (alias != null && alias.isBlank()) {
            throw GradleException("Missing required release-signing environment variable: FRIDGETRACK_KEY_ALIAS")
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2025.12.00")
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation("androidx.core:core-ktx:1.20.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.activity:activity-compose:1.10.0")

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.navigation:navigation-compose:2.8.5")

    // CameraX
    val cameraXVersion = "1.4.1"
    implementation("androidx.camera:camera-core:$cameraXVersion")
    implementation("androidx.camera:camera-camera2:$cameraXVersion")
    implementation("androidx.camera:camera-lifecycle:$cameraXVersion")
    implementation("androidx.camera:camera-view:$cameraXVersion")

    // FOSS barcode scanning (ZXing core, Apache-2.0) and OCR (tess-two, Apache-2.0)
    implementation("com.google.zxing:core:3.5.3")
    implementation("com.rmtheis:tess-two:9.1.0")

    // Networking
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")

    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
