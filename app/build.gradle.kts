import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// ---- Release signing (from environment variables) ----

fun releaseEnv(name: String, trim: Boolean = true): String? =
    System.getenv(name)
        ?.let { if (trim) it.trim() else it }
        ?.takeIf { it.isNotEmpty() }

val releaseKeystorePath = releaseEnv("RELEASE_KEYSTORE_PATH")
val releaseStorePassword = releaseEnv("RELEASE_STORE_PASSWORD", trim = false)
val releaseKeyAlias = releaseEnv("RELEASE_KEY_ALIAS")
val releaseKeyPassword = releaseEnv("RELEASE_KEY_PASSWORD", trim = false)

val signingValues =
    listOf(releaseKeystorePath, releaseStorePassword, releaseKeyAlias, releaseKeyPassword)
val hasReleaseSigning = signingValues.all { it != null }

// All or nothing: fail fast instead of silently producing an unsigned release.
check(hasReleaseSigning || signingValues.all { it == null }) {
    "Incomplete release signing: set all RELEASE_* signing variables, or none."
}
check(releaseKeystorePath == null || file(releaseKeystorePath).isFile) {
    "RELEASE_KEYSTORE_PATH does not point to a file."
}

android {
    namespace = "com.amnabd.nabdphone"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.amnabd.nabdphone"
        minSdk = 28
        targetSdk = 36
        versionCode = 20
        versionName = "0.3.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildFeatures {
        buildConfig = true
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(releaseKeystorePath!!)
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
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            // null when no signing variables are set: the release stays unsigned.
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs {
            // libnabdfunnel.so is executed as a process, so it must exist
            // as a real file in nativeLibraryDir.
            useLegacyPackaging = true
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20231013")
}
