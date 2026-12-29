import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

val sdkDirPath: String = localProps.getProperty("sdk.dir")
    ?: System.getenv("ANDROID_HOME")
    ?: "/opt/android-sdk"

val ndkDirFile: File = run {
    val explicit = localProps.getProperty("ndk.dir")
    if (explicit != null && File(explicit).exists()) {
        File(explicit)
    } else {
        val ndkRoot = File(sdkDirPath, "ndk")
        ndkRoot.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }?.lastOrNull()
            ?: File(sdkDirPath, "ndk/28.2.13676358")
    }
}

val generatedJniLibsDir = layout.buildDirectory.dir("generated/nativeDaemonJniLibs")

val buildNativeDaemon = tasks.register("buildNativeDaemon") {
    group = "build"
    description = "Compile lg_magic_daemon PIE binary for armeabi-v7a and arm64-v8a into jniLibs"

    val cppDir = file("src/main/cpp")
    inputs.files(
        fileTree(cppDir) {
            include("*.c", "*.h")
        }
    )
    outputs.dir(generatedJniLibsDir)

    doLast {
        val osName = System.getProperty("os.name").lowercase()
        val isWindows = osName.contains("win")
        val isMac = osName.contains("mac")
        val defaultPrebuilt = when {
            isWindows -> "windows-x86_64"
            isMac -> "darwin-x86_64"
            else -> "linux-x86_64"
        }
        val ext = if (isWindows) ".cmd" else ""

        val prebuiltDir = File(ndkDirFile, "toolchains/llvm/prebuilt")
        val hostPrebuilt = prebuiltDir.listFiles()
            ?.firstOrNull { it.isDirectory && File(it, "bin").exists() }
            ?: File(prebuiltDir, defaultPrebuilt)
        val toolchainBin = File(hostPrebuilt, "bin")
        require(toolchainBin.exists()) {
            "Android NDK LLVM toolchain not found at: $toolchainBin"
        }

        val sources = listOf(
            "main.c",
            "lg_protocol.c",
            "airmouse.c",
            "hidraw_scanner.c",
            "uinput_device.c"
        ).map { File(cppDir, it).absolutePath }

        val targets = listOf(
            "armeabi-v7a" to "armv7a-linux-androideabi24-clang$ext",
            "arm64-v8a" to "aarch64-linux-android24-clang$ext"
        )

        targets.forEach { (abi, compilerName) ->
            val compiler = File(toolchainBin, compilerName)
            require(compiler.exists()) { "NDK compiler missing: $compiler" }

            val outDir = File(generatedJniLibsDir.get().asFile, abi)
            outDir.mkdirs()
            val outBin = File(outDir, "liblg_magic_daemon.so")

            val cmd = mutableListOf(
                compiler.absolutePath,
                "-std=c11",
                "-O2",
                "-Wall",
                "-Wextra",
                "-fPIE",
                "-pie",
                "-Wl,-z,max-page-size=16384",
                "-o",
                outBin.absolutePath
            )
            cmd.addAll(sources)
            cmd.add("-lm")

            val proc = ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .start()
            val output = proc.inputStream.bufferedReader().readText()
            val code = proc.waitFor()
            if (code != 0) {
                throw GradleException("Failed compiling native daemon for $abi:\n$output")
            }
            outBin.setExecutable(true, false)
            logger.lifecycle("Built native daemon for $abi -> ${outBin.absolutePath} (${outBin.length()} bytes)")
        }
    }
}

android {
    namespace = "com.lgmagic.pointer"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.lgmagic.pointer"
        minSdk = 24
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0"

        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    sourceSets {
        getByName("main") {
            jniLibs.srcDir(generatedJniLibsDir)
        }
    }

    packaging {
        jniLibs {
            // Ensure liblg_magic_daemon.so is extracted to nativeLibraryDir with +x permissions on Android 14
            useLegacyPackaging = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

tasks.named("preBuild") {
    dependsOn(buildNativeDaemon)
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
