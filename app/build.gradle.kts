import java.util.Properties

plugins { id("com.android.application") }

val companionDir = rootProject.file("companion")
val companionModule = companionDir.resolve("module")
val companionProperties = Properties().apply {
    companionModule.resolve("module.prop").reader(Charsets.UTF_8).use(::load)
}
val companionAssets = layout.buildDirectory.dir("generated/companionAssets")

val signingProperties = providers.environmentVariable("GALAXY_CODEC_SIGNING_PROPERTIES").orNull?.let { path ->
    Properties().apply { file(path).reader(Charsets.UTF_8).use(::load) }
}

android {
    namespace = "net.ryuya_dev.galaxycodectools"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    buildToolsVersion = "37.0.0"
    ndkVersion = "29.0.13113456"
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    defaultConfig {
        externalNativeBuild {
            cmake {
                abiFilters("arm64-v8a")
                arguments += "-DANDROID_STL=c++_static"
            }
        }
        applicationId = "net.ryuya_dev.galaxycodectools"
        minSdk = 34
        targetSdk = 37
        versionCode = 104
        versionName = "0.3.62"
        buildConfigField("String", "COMPANION_MODULE_ID", "\"${companionProperties.getProperty("id")}\"")
        buildConfigField("String", "COMPANION_VERSION_NAME", "\"${companionProperties.getProperty("version")}\"")
        buildConfigField("int", "COMPANION_VERSION_CODE", companionProperties.getProperty("versionCode").toInt().toString())
        ndk {
            abiFilters += "arm64-v8a"
        }
    }
    androidResources {
        // 自アプリの翻訳ロケールのみを保持し、Material / AndroidX の未使用ロケールを除外
        localeFilters += listOf("en", "ja", "ko", "zh-rCN", "zh-rTW", "ru", "pt-rBR", "in", "tr", "es")
    }
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
    buildFeatures { buildConfig = true }
    sourceSets.getByName("main").assets.directories.add(companionAssets.get().asFile.path)
    buildTypes {
        release {
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            vcsInfo { include = false }
        }
    }
    packaging {
        jniLibs {
            // Vector / ホストプロセスからの直接ロードおよび 16KiB アライメント維持のため非圧縮配置を強制
            useLegacyPackaging = false
        }
        resources {
            // libxposed メタデータ (META-INF/xposed/**) と assets/** を残し、不要なメタデータのみ除外
            excludes +=
                listOf(
                    "DebugProbesKt.bin",
                    "kotlin/**",
                    "kotlin-tooling-metadata.json",
                    "META-INF/*.version",
                    "META-INF/androidx/**",
                    "META-INF/services/kotlinx.*",
                    "META-INF/LICENSE*",
                    "META-INF/NOTICE*",
                    "META-INF/DEPENDENCIES",
                    "META-INF/AL2.0",
                    "META-INF/LGPL2.1",
                    "META-INF/*.kotlin_module",
                    "META-INF/com/android/build/gradle/app-metadata.properties",
                )
        }
    }
    signingProperties?.let { credentials ->
        signingConfigs.create("distribution") {
            storeFile = file(requireNotNull(credentials.getProperty("storeFile")))
            storePassword = requireNotNull(credentials.getProperty("storePassword"))
            keyAlias = requireNotNull(credentials.getProperty("keyAlias"))
            keyPassword = requireNotNull(credentials.getProperty("keyPassword"))
        }
        buildTypes.getByName("release").signingConfig = signingConfigs.getByName("distribution")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// NDK の解決とパッチャーの生成はアセットが必要なときだけ行う。
val companionTools = androidComponents.sdkComponents.ndkDirectory.map { ndk ->
    ndk.dir("toolchains/llvm/prebuilt").asFile.listFiles().orEmpty()
        .map { it.resolve("bin") }
        .firstOrNull { it.resolve("aarch64-linux-android34-clang++").canExecute() && it.resolve("llvm-strip").canExecute() }
        ?: error("NDK に arm64 用のコンパイラと llvm-strip が見つかりません")
}
val companionBinary = layout.buildDirectory.file("intermediates/companion/codec_patcher")
val compileCompanionPatcher = tasks.register<Exec>("compileCompanionPatcher") {
    val sources = listOf("codec_patcher", "patch_bt_audio_hal", "patch_bt_nvm", "patch_audio_policy")
        .map { companionDir.resolve("patcher/$it.cpp") }
    val compiler = companionTools.get().resolve("aarch64-linux-android34-clang++")
    inputs.files(sources, compiler)
    outputs.file(companionBinary)
    commandLine(compiler, "-std=c++20", "-Os", "-ffunction-sections", "-fdata-sections",
        "-Wall", "-Wextra", "-Werror", "-static-libstdc++", "-Wl,--gc-sections", "-Wl,-z,max-page-size=16384",
        *sources.toTypedArray(), "-o", companionBinary.get().asFile)
}
val stripCompanionPatcher = tasks.register<Exec>("stripCompanionPatcher") {
    val strip = companionTools.get().resolve("llvm-strip")
    val binary = layout.buildDirectory.file("intermediates/companion/stripped/codec_patcher")
    inputs.files(compileCompanionPatcher, strip)
    outputs.file(binary)
    commandLine(strip, "-o", binary.get().asFile, companionBinary.get().asFile)
}
val packageCompanionAsset = tasks.register<Zip>("packageCompanionAsset") {
    archiveFileName.set("aptx_adaptive_companion.zip")
    destinationDirectory.set(companionAssets.map { it.dir("companion") })
    from(companionModule) {
        include("module.prop")
        filePermissions { unix("0644") }
    }
    from(companionModule) {
        include("customize.sh", "post-fs-data.sh", "service.sh", "uninstall.sh", "qhs.sh", "apm.sh", "audio.sh", "live_apply.sh")
        filePermissions { unix("0755") }
    }
    from(stripCompanionPatcher) {
        into("bin")
        filePermissions { unix("0755") }
    }
}
tasks.configureEach {
    if ((name.startsWith("merge") && name.endsWith("Assets")) ||
        (name.startsWith("lint") && name.contains("Analyze")) ||
        (name.startsWith("generate") && name.contains("Lint"))) {
        dependsOn(packageCompanionAsset)
    }
}

dependencies {
    implementation("com.google.android.material:material:1.14.0")
    implementation("dev.ryuya.xposedkit:xposed-runtime-kit:0.2.3")
    implementation("org.luckypray:dexkit:2.3.1")
    compileOnly("io.github.libxposed:api:102.0.0")
    implementation("io.github.libxposed:service:102.0.0")
    testImplementation("junit:junit:4.13.2")
}

val rustOutput = layout.buildDirectory.dir("rust")
val buildLhdcv5Encoder = tasks.register<Exec>("buildLhdcv5Encoder") {
    val source = file("src/main/cpp/third_party/lhdcv5")
    val cargoBin = File(System.getProperty("user.home"), ".cargo/bin")
    val path = System.getenv("PATH").orEmpty().split(File.pathSeparator).filter(String::isNotBlank)
    val search = (path + cargoBin.absolutePath).distinct()
    val cargo = search.map { File(it, "cargo") }.firstOrNull { it.canExecute() && it.isFile }
        ?: error("Cargo が見つかりません。Rust と aarch64-linux-android ターゲットを追加してください。")
    workingDir(source)
    environment("PATH", search.joinToString(File.pathSeparator))
    inputs.files(source.resolve("Cargo.toml"), source.resolve("Cargo.lock"), source.resolve(".cargo/config.toml"))
    inputs.files(fileTree(source.resolve("src")) { include("**/*.rs") })
    outputs.file(rustOutput.map { it.file("aarch64-linux-android/release/liblhdcv5_encoder_rust.a") })
    commandLine(cargo, "build", "--release", "--offline", "--locked", "--target", "aarch64-linux-android",
        "--target-dir", rustOutput.get().asFile)
}

tasks.configureEach {
    if (name.startsWith("configureCMake") || name.startsWith("buildCMake")) dependsOn(buildLhdcv5Encoder)
}
