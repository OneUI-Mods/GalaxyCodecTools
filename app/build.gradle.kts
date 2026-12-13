import java.util.Properties

plugins { id("com.android.application") }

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
        versionCode = 12
        versionName = "0.3.0"
        ndk {
            abiFilters += "arm64-v8a"
        }
    }
    androidResources {
        // 自アプリの翻訳ロケールのみを保持し、Material / AndroidX の未使用ロケールを除外
        localeFilters += listOf("en", "ja")
    }
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
    buildFeatures { buildConfig = true }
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

dependencies {
    implementation("com.google.android.material:material:1.14.0")
    implementation("org.luckypray:dexkit:2.3.0")
    compileOnly("io.github.libxposed:api:102.0.0")
    testImplementation("junit:junit:4.13.2")
}
