plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.github.korenkrita.simulsub"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.korenkrita.simulsub"
        minSdk = 29 // AudioPlaybackCapture
        targetSdk = 35
        versionCode = 29
        versionName = "1.0.9"
        ndk { abiFilters += "arm64-v8a" }
    }

    // the speech models in assets/models (setup.sh): stored, so sherpa-onnx reads them from the APK without inflating
    androidResources { noCompress += "onnx" }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    buildFeatures { aidl = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { buildConfig = true }
    // The sherpa-onnx AAR also ships its C and C++ API libraries; the Kotlin API only loads libsherpa-onnx-jni.so, which links none of their symbols.
    // useLegacyPackaging: .so files are stored compressed in the APK (release APK 13.6 MB at d83a627) and extracted
    // on install, so the installed footprint is larger (APK + extracted libraries) and the first install is slower.
    // The root fallback runs PrivCapture as a standalone dex under app_process (assets/priv/priv-capture.dex).
    // Built from the same source as the Shizuku user service; d8 comes from the Android SDK build-tools.
    androidResources { noCompress += "dex" }
    packaging {
        jniLibs {
            excludes += listOf("**/libsherpa-onnx-c-api.so", "**/libsherpa-onnx-cxx-api.so")
            useLegacyPackaging = true
        }
    }
}

dependencies {
    implementation(project(":core"))
    implementation(files("libs/sherpa-onnx-static-link-onnxruntime-1.13.8.aar"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    // Jev and online MT: a Call can be cancelled before it runs, so stop never lets a request go out afterwards
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.android.material:material:1.12.0")
    // Shizuku / Sui: the privileged capture user service (PrivCaptureService) runs under shell/root through it
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    // DLNA cast receiver (MediaRenderer): Media3 ExoPlayer plays the cast video / audio
    implementation("androidx.media3:media3-exoplayer:1.8.0")
    implementation("androidx.media3:media3-exoplayer-hls:1.8.0")
    implementation("androidx.media3:media3-ui:1.8.0")
    // video rotation (ScaleAndRotateTransformation) for the cast player; app/libs is gitignored like the sherpa AARs,
    // so this 260 KB AAR is committed on its own (dl.google.com / mirrors are unreliable on some networks)
    implementation(files("libs/media3-effect-1.8.0.aar"))
    // ExoPlayer's HTTP stack: OkHttp, with the proxy turned off for LAN cast sources (a VPN's HTTP proxy would
    // otherwise answer 502 for the phone's LAN address)
    implementation("androidx.media3:media3-datasource-okhttp:1.8.0")
    testImplementation("junit:junit:4.13.2")
    // org.json is part of Android but stubbed out in local unit tests; the reference implementation stands in
    testImplementation("org.json:json:20240303")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}

// ── the standalone dex for the root capture (assets/priv/priv-capture.dex) ─────────────────────────────────────
// The app's own dexes cannot be loaded by app_process from another process's classpath (dexopt / permissions), so
// PrivCapture.java is compiled into a small, self-contained dex and shipped as an asset; a root helper extracts it
// into the app's private files directory and runs it. It lands in the generated assets dir the APK packs.
val privAssetDir = layout.buildDirectory.dir("generated/privAssets")
val privDexTask = tasks.register("buildPrivCaptureDex") {
    val src = file("src/main/java/io/github/korenkrita/simulsub/priv/PrivCapture.java")
    val outDir = privAssetDir.get().asFile
    val out = File(File(outDir, "priv"), "priv-capture.dex")
    inputs.file(src)
    outputs.file(out)
    doLast {
        val sdk = System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT")
            ?: error("ANDROID_HOME is needed to build priv-capture.dex (d8)")
        val buildTools = File(sdk, "build-tools").listFiles()?.filter { File(it, "d8").isFile }?.maxByOrNull { it.name }
            ?: error("no build-tools d8 under $sdk")
        val androidJar = File(sdk, "platforms").listFiles()?.map { File(it, "android.jar") }?.filter { it.isFile }?.maxByOrNull { it.parentFile.name }
            ?: error("no android.jar under $sdk/platforms")
        val work = File(temporaryDir, "dex")
        work.deleteRecursively(); work.mkdirs()
        val classes = File(work, "cls").apply { mkdirs() }
        exec { commandLine("javac", "-cp", androidJar.absolutePath, "-d", classes.absolutePath, src.absolutePath) }
        val dexOut = File(work, "out").apply { mkdirs() }
        val classFiles = classes.walkTopDown().filter { it.isFile && it.name.endsWith(".class") }.map { it.absolutePath }.toList()
        exec {
            commandLine(listOf(File(buildTools, "d8").absolutePath, "--min-api", "29", "--lib", androidJar.absolutePath,
                "--output", dexOut.absolutePath) + classFiles)
        }
        out.parentFile.mkdirs()
        File(dexOut, "classes.dex").copyTo(out, overwrite = true)
    }
}
android.sourceSets["main"].assets.srcDir(privAssetDir)
tasks.named("preBuild") { dependsOn(privDexTask) }
