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
    ndkVersion = "27.2.12479018"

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

val funnelDaemonDir = rootProject.file("funnel-daemon")
val funnelSoFile = file("src/main/jniLibs/arm64-v8a/libnabdfunnel.so")
val funnelTargetOs = "android"
val funnelTargetArch = "arm64"
val funnelTargetApi = 28

fun probeFirstLine(vararg cmd: String): String? = try {
    val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
    val out = p.inputStream.bufferedReader().readText().lineSequence().firstOrNull()?.trim()
    if (p.waitFor() == 0 && !out.isNullOrBlank()) out else null
} catch (_: Exception) {
    null
}

val buildFunnelDaemon by tasks.registering {
    group = "build"
    description = "Builds libnabdfunnel.so from funnel-daemon/ when missing or out of date."

    val osName = System.getProperty("os.name").lowercase()
    val (hostTag, clangExt) = when {
        osName.contains("win") -> "windows-x86_64" to ".cmd"
        osName.contains("mac") -> "darwin-x86_64" to ""
        else -> "linux-x86_64" to ""
    }
    val ndkDir = System.getenv("ANDROID_NDK_HOME")?.takeIf { it.isNotBlank() }?.let(::file)
        ?: android.ndkDirectory
    val clangFile = ndkDir.resolve("toolchains/llvm/prebuilt/$hostTag/bin/aarch64-linux-android${funnelTargetApi}-clang$clangExt")
        .takeIf { it.exists() }

    val goVersion = probeFirstLine("go", "version") ?: "missing"
    val clangVersion = clangFile?.let { probeFirstLine(it.absolutePath, "--version") } ?: "missing"
    val allowMissingFunnel = findProperty("allowMissingFunnel")?.toString()?.toBoolean() == true
    val isReleaseBuild = gradle.startParameter.taskNames.any { it.contains("release", ignoreCase = true) }

    inputs.files(fileTree(funnelDaemonDir) { include("**/*.go", "go.mod", "go.sum") })
    inputs.property("goVersion", goVersion)
    inputs.property("ndkVersion", android.ndkVersion)
    inputs.property("clangVersion", clangVersion)
    inputs.property("targetOs", funnelTargetOs)
    inputs.property("targetArch", funnelTargetArch)
    inputs.property("targetApi", funnelTargetApi)
    outputs.file(funnelSoFile)
    outputs.upToDateWhen { funnelSoFile.exists() }

    doLast {
        if (goVersion == "missing" || clangFile == null) {
            if (isReleaseBuild || !allowMissingFunnel || funnelSoFile.exists()) {
                throw GradleException(
                    "Cannot build/verify libnabdfunnel.so: go='$goVersion', ndk='${android.ndkVersion}', clang='${clangFile?.absolutePath ?: "missing"}'. " +
                        "Install Go and NDK ${android.ndkVersion} (or pass -PallowMissingFunnel=true only for LOCAL_ONLY debug builds without an existing .so)."
                )
            }
            logger.warn("Skipping libnabdfunnel.so build (-PallowMissingFunnel=true); LOCAL_ONLY debug build.")
            return@doLast
        }

        funnelSoFile.parentFile.mkdirs()
        val proc = ProcessBuilder(
            "go", "build", "-trimpath", "-buildvcs=false",
            "-ldflags=-s -w -buildid=",
            "-o", funnelSoFile.absolutePath, "."
        ).apply {
            directory(funnelDaemonDir)
            environment()["CGO_ENABLED"] = "1"
            environment()["GOOS"] = funnelTargetOs
            environment()["GOARCH"] = funnelTargetArch
            environment()["CC"] = clangFile.absolutePath
            redirectErrorStream(true)
        }.start()

        val output = proc.inputStream.bufferedReader().readText()
        val exit = proc.waitFor()
        if (output.isNotBlank()) {
            if (exit == 0) logger.info(output.trim()) else logger.error(output.trim())
        }
        if (exit != 0) {
            throw GradleException("go build for libnabdfunnel.so failed (exit $exit):\n$output")
        }
        if (!funnelSoFile.exists()) {
            throw GradleException("go build succeeded but ${funnelSoFile.absolutePath} was not produced.")
        }
    }
}

tasks.named("preBuild").configure {
    dependsOn(buildFunnelDaemon)
}
