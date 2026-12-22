import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val abis: List<String> = (findProperty("share2stik.abis") as String? ?: "arm64-v8a")
    .split(",").map { it.trim() }.filter { it.isNotEmpty() }

val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
// Release signing: key.properties (gitignored) points at the keystore kept outside the repo.
// Without it, release builds come out unsigned (and can't update an installed release).
val keyProps = Properties().apply {
    val f = rootProject.file("key.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
val hasReleaseKey = keyProps.getProperty("storeFile")?.let { file(it).exists() } == true

// The GitHub repo ("owner/name") whose Releases carry the APKs. Empty = updater off.
val updateRepo: String = (findProperty("share2stik.updateRepo") as String? ?: "").trim()

val sdkDir: String = localProps.getProperty("sdk.dir") ?: System.getenv("ANDROID_HOME") ?: ""
val ndkVersionUsed = "29.0.14206865"

android {
    namespace = "app.share2stik"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }
    ndkVersion = ndkVersionUsed

    defaultConfig {
        // Never change this once published: Android and WhatsApp would see a different app. The code's
        // namespace is still app.share2stik (the JNI entry point is named after it).
        applicationId = "app.magpiestickers"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        ndk { abiFilters += abis }
        val authority = "$applicationId.stickercontentprovider"
        manifestPlaceholders["stickerAuthority"] = authority
        buildConfigField("String", "STICKER_AUTHORITY", "\"$authority\"")
        buildConfigField("String", "UPDATE_REPO", "\"$updateRepo\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (hasReleaseKey) {
            create("release") {
                storeFile = file(keyProps.getProperty("storeFile"))
                storePassword = keyProps.getProperty("storePassword")
                keyAlias = keyProps.getProperty("keyAlias")
                keyPassword = keyProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            // Same key as releases when it is here, so a release installs over a debug build (and
            // back) and keeps the packs.
            if (hasReleaseKey) signingConfig = signingConfigs.getByName("release")
        }
        release {
            // R8 stays off: youtubedl-android (Jackson reflection), the JNI core and the WhatsApp
            // provider would all need keep rules, and the APK is ~all native payload anyway.
            isMinifyEnabled = false
            if (hasReleaseKey) signingConfig = signingConfigs.getByName("release")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    // ScreenshotsTest draws the real screens when -Pmagpie.shots=DIR is set; it needs the resources
    // and the Rust core built for this computer (cd core && cargo build --release).
    testOptions.unitTests {
        isIncludeAndroidResources = true
        all { t ->
            (project.findProperty("magpie.shots") as String?)?.let {
                t.systemProperty("magpie.shots", it)
                (project.findProperty("magpie.promo") as String?)?.let { p -> t.systemProperty("magpie.promo", p) }
                t.jvmArgs("-Djava.library.path=${rootProject.file("core/target/release")}")
                t.maxHeapSize = "2g"
                t.outputs.upToDateWhen { false }
            }
        }
    }

    packaging {
        // youtubedl-android runs python/ffmpeg from nativeLibraryDir: they must be extracted.
        jniLibs.useLegacyPackaging = true
        // Zip archives named .so (python, ffmpeg payloads): not ELF, so do not try to strip them.
        jniLibs.keepDebugSymbols += listOf("**/libpython.zip.so", "**/libffmpeg.zip.so")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

// Rust core -> app/src/main/jniLibs/<abi>/libshare2stik_core.so, via cargo-ndk.
val cargoBin: String = (findProperty("share2stik.cargo") as String?)
    ?: System.getenv("CARGO")
    ?: "${System.getProperty("user.home")}/.cargo/bin/cargo"
val coreDir = rootProject.file("core")
val jniOut = file("src/main/jniLibs")

val buildRustCore by tasks.registering(Exec::class) {
    group = "build"
    description = "Builds the Rust core for ${abis.joinToString()} with cargo-ndk"
    workingDir = coreDir
    inputs.dir(coreDir.resolve("src"))
    inputs.file(coreDir.resolve("Cargo.toml"))
    inputs.property("abis", abis.joinToString(","))
    outputs.dir(jniOut)
    val cargoHome = File(cargoBin).parentFile
    environment("PATH", "${cargoHome.absolutePath}:${System.getenv("PATH")}")
    environment("ANDROID_NDK_HOME", "$sdkDir/ndk/$ndkVersionUsed")
    environment("ANDROID_HOME", sdkDir)
    val args = mutableListOf(cargoBin, "ndk")
    abis.forEach { args += listOf("-t", it) }
    args += listOf("-P", "26", "-o", jniOut.absolutePath, "build", "--release")
    commandLine(args)
}

tasks.named("preBuild") { dependsOn(buildRustCore) }

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons)
    implementation(libs.compose.ui.tooling.preview)
    debugImplementation(libs.compose.ui.tooling)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.ui)
    implementation(libs.media3.datasource.okhttp)
    implementation(libs.youtubedl.library)
    implementation(libs.youtubedl.ffmpeg)
    implementation(libs.mlkit.subject.segmentation)
    implementation(libs.mlkit.selfie.segmentation)
    testImplementation(libs.junit)
    // Real Canvas, Bitmap and org.json on the host, for the sticker-picture and settings tests.
    testImplementation(libs.robolectric)
}
