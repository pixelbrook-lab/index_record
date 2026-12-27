import java.util.Properties
import java.util.concurrent.TimeUnit

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("io.objectbox")
    kotlin("kapt")
}

fun getGitCommitCount(): Int {
    return try {
        val process = ProcessBuilder("git", "rev-list", "--count", "HEAD")
            .directory(project.rootDir)
            .redirectOutput(ProcessBuilder.Redirect.PIPE)
            .redirectError(ProcessBuilder.Redirect.PIPE)
            .start()
        val completed = process.waitFor(5, TimeUnit.SECONDS)
        if (completed && process.exitValue() == 0) {
            process.inputStream.bufferedReader().readText().trim().toIntOrNull() ?: 1
        } else {
            1
        }
    } catch (_: Exception) {
        1
    }
}

kapt {
    correctErrorTypes = true
}

android {
    namespace = "com.melonhu.indexrecord"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.melonhu.indexrecord"
        minSdk = 26
        targetSdk = 34
        // Source archives and shallow clones may have no usable Git history.
        versionCode = getGitCommitCount().coerceAtLeast(230)
        versionName = "0.16.1"
        resourceConfigurations += listOf("zh", "zh-rCN", "zh-rTW", "zh-rHK", "en")
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = true
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        // 【修复1】使用新版 API 解决 pickFirst 弃用警告
        jniLibs {
            pickFirsts.add("lib/**/libobjectbox-jni.so")
            useLegacyPackaging = true
        }
    }

    signingConfigs {
        val localProps = Properties().apply {
            val file = rootProject.file("local.properties")
            if (file.exists()) file.inputStream().use { load(it) }
        }
        val releaseStorePath = System.getenv("SIGNING_KEYSTORE_PATH")
            ?: localProps.getProperty("signing.storeFile")
        val releaseStorePassword = System.getenv("SIGNING_STORE_PASSWORD")
            ?: localProps.getProperty("signing.storePassword")
        val releaseKeyAlias = System.getenv("SIGNING_KEY_ALIAS")
            ?: localProps.getProperty("signing.keyAlias")
        val releaseKeyPassword = System.getenv("SIGNING_KEY_PASSWORD")
            ?: localProps.getProperty("signing.keyPassword")

        if (!releaseStorePath.isNullOrBlank() &&
            !releaseStorePassword.isNullOrBlank() &&
            !releaseKeyAlias.isNullOrBlank() &&
            !releaseKeyPassword.isNullOrBlank()
        ) {
            create("release") {
                storeFile = rootProject.file(releaseStorePath)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.findByName("release")
                ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }
    kotlinOptions {
        jvmTarget = "17"
        freeCompilerArgs += listOf("-Xskip-metadata-version-check")
    }
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.0.4")

    // Android Core
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.7.0")
    implementation("androidx.activity:activity-compose:1.9.0")

    // Compose
    val composeBom = platform("androidx.compose:compose-bom:2024.06.00")
    implementation(composeBom)
    androidTestImplementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3:1.5.0-alpha22")
    implementation("androidx.compose.material:material-icons-extended")

    // Navigation
    implementation("androidx.navigation:navigation-compose:2.7.6")

    // Gson
    implementation("com.google.code.gson:gson:2.10.1")
    implementation("org.jsoup:jsoup:1.17.2")
        implementation("org.brotli:dec:0.1.2")

    // Markdown & Syntax & Math
    implementation("dev.snipme:highlights:1.1.0")
    implementation("io.github.erweixin:ratex-android:0.1.8")
    implementation("org.commonmark:commonmark:0.24.0")
    implementation("org.commonmark:commonmark-ext-gfm-tables:0.24.0")
    implementation("org.commonmark:commonmark-ext-autolink:0.24.0")
    implementation("org.commonmark:commonmark-ext-gfm-strikethrough:0.24.0")
    implementation("org.commonmark:commonmark-ext-footnotes:0.24.0")

    // 使用应用内 MP4 extractor，避免系统 VideoView 无法解析部分 𝕏 GIF。
    implementation("androidx.media3:media3-exoplayer:1.3.1")


    implementation("io.coil-kt:coil-compose:2.6.0")
    implementation("io.coil-kt:coil-gif:2.6.0")
    implementation("androidx.palette:palette-ktx:1.0.0")

    // ObjectBox Browser
    debugImplementation("io.objectbox:objectbox-android-objectbrowser:3.7.1")

    testImplementation("junit:junit:4.13.2")
    // Exercise the exact Java projection used inside Reddit's hooked process (Android supplies org.json).
    testImplementation("org.json:json:20240303")
    testImplementation("androidx.sqlite:sqlite-bundled-jvm:2.7.1")

    // Modern Xposed (API 102)
    compileOnly("io.github.libxposed:api:102.0.0")
    implementation("io.github.libxposed:service:102.0.0")

    // Search: SQLite FTS5 (bundled SQLite with FTS5 enabled), LiteRT-LM EmbeddingGemma 2, ML Kit OCR
    implementation("androidx.sqlite:sqlite:2.7.1")
    implementation("androidx.sqlite:sqlite-bundled:2.7.1")
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.19.1")
    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
}

// 【修复2】解决 Configuration not found 问题
// 使用 afterEvaluate 确保在 Android 插件创建完配置后再执行排除逻辑
project.afterEvaluate {
    // 只有在 debug 模式下才排除 objectbox-android (因为 objectbrowser 自带了)
    // 防止类重复冲突
    configurations.findByName("debugRuntimeClasspath")?.exclude(group = "io.objectbox", module = "objectbox-android")
    // libxposed 102.0.0 的 aar metadata 中 minCompileSdk 声明为 37，忽略此项检查
    tasks.matching { it.name.contains("AarMetadata") }.configureEach {
        enabled = false
    }
}
