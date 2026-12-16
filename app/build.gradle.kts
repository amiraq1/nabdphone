plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

fun releaseEnv(name: String, trim: Boolean = true): String? =
    System.getenv(name)?.let { if (trim) it.trim() else it }?.takeIf { it.isNotEmpty() }

val releaseKeystoreFile = releaseEnv("RELEASE_KEYSTORE_PATH")?.let { file(it) }?.takeIf { it.isFile }
val releaseStorePassword = releaseEnv("RELEASE_STORE_PASSWORD", trim = false)
val releaseKeyAlias = releaseEnv("RELEASE_KEY_ALIAS")
val releaseKeyPassword = releaseEnv("RELEASE_KEY_PASSWORD", trim = false)
val hasReleaseSigning = releaseKeystoreFile != null &&
    releaseStorePassword != null &&
    releaseKeyAlias != null &&
    releaseKeyPassword != null

android {
    namespace = "com.amnabd.nabdphone"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.amnabd.nabdphone"
        minSdk = 28
        targetSdk = 36
        versionCode = 2
        versionName = "0.2.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = releaseKeystoreFile
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    packaging {
        jniLibs {
            // libnabdfunnel.so is executed as a process, so it must exist as a real file in nativeLibraryDir.
            useLegacyPackaging = true
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    // Phase 1 background display: ADB TLS + SPAKE2 pairing (see THIRD_PARTY_NOTICES.md).
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
    implementation("org.conscrypt:conscrypt-android:2.5.3")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20231013")
}