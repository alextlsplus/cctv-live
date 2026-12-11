plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 在 GitHub Actions 中构建时自动用 "<owner>/<repo>" 填充默认远程配置地址；
// 本地构建则保留占位符，用户可在「设置」中改写。
val ghRepo: String = System.getenv("GITHUB_REPOSITORY")?.takeIf { it.contains('/') } ?: "<OWNER>/<REPO>"
val buildNumber: Int = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1

android {
    namespace = "com.cctvlive.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.cctvlive.app"
        minSdk = 21
        targetSdk = 35
        versionCode = buildNumber
        versionName = "1.0.$buildNumber"
        vectorDrawables.useSupportLibrary = true
        buildConfigField("String", "GITHUB_REPO", "\"$ghRepo\"")
        buildConfigField(
            "String",
            "DEFAULT_REMOTE_CONFIG_URL",
            "\"https://cdn.jsdelivr.net/gh/$ghRepo@main/channels.json\""
        )
    }

    signingConfigs {
        // 使用仓库内固定的调试签名，保证每次云端编译出的 APK 签名一致，可直接覆盖安装升级
        getByName("debug") {
            storeFile = rootProject.file("keystore/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/AL2.0",
                "META-INF/LGPL2.1",
                "META-INF/*.version",
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
            )
        }
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    // 必须使用 _nio 变体：NewPipeExtractor 在 API 21 上依赖 java.nio.file / URLDecoder(Charset) 等脱糖 API
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs_nio:2.0.4")

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.google.code.gson:gson:2.11.0")

    // Media3 锁定 1.8.0：1.9.0 起 minSdk 提升，不再支持 API 21
    implementation("androidx.media3:media3-exoplayer:1.8.0")
    implementation("androidx.media3:media3-exoplayer-hls:1.8.0")
    implementation("androidx.media3:media3-datasource-okhttp:1.8.0")
    implementation("androidx.media3:media3-ui:1.8.0")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.okhttp3:okhttp-dnsoverhttps:4.12.0")
    implementation("org.conscrypt:conscrypt-android:2.10.0")

    implementation("com.github.teamnewpipe:NewPipeExtractor:v0.26.5")
}
