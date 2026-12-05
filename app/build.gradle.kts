plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "Shirakawa.LocalCueWord"
    compileSdk = 35
    buildToolsVersion = "35.0.0"
    // 固定 NDK / CMake 版本，CI 里由 setup-android 预装
    ndkVersion = "27.0.12077973"

    defaultConfig {
        applicationId = "Shirakawa.LocalCueWord"
        minSdk = 26
        targetSdk = 35
        versionCode = 30904000
        versionName = "3.9.4"

        // 本地推理引擎（llama.cpp）只编 arm64：手机基本都是它；其它 ABI 上引擎会显示“不可用”，其余功能不受影响。
        externalNativeBuild {
            cmake {
                abiFilters += "arm64-v8a"
                // debug 包也要 Release 优化，否则推理会慢几十倍
                // Vulkan 1.1 的符号（如 vkGetPhysicalDeviceFeatures2）要 API 29 的 libvulkan；Android 9 及以下本地引擎会提示不可用，其余功能不受影响
                arguments += listOf("-DCMAKE_BUILD_TYPE=Release", "-DANDROID_STL=c++_static", "-DANDROID_PLATFORM=android-29")
            }
        }
    }

    packaging {
        // 动态后端和 NPU 的 DSP 内核库必须作为真实文件存在于 nativeLibraryDir 才能被加载
        jniLibs { useLegacyPackaging = true }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    // 签名凭据只从环境变量 / Gradle 属性读取（CI 里来自 GitHub Actions Secrets），源码里不放任何 keystore 或密码。
    // 没有提供时：release 退回 Android 默认 debug 签名，仅供本地试装，CI 不会把它发布为正式版。
    val releaseKeystore = (System.getenv("KEYSTORE_FILE") ?: (findProperty("KEYSTORE_FILE") as String?))?.takeIf { it.isNotBlank() }
    val releaseStorePw = System.getenv("KEYSTORE_PASSWORD") ?: (findProperty("KEYSTORE_PASSWORD") as String?)
    val releaseAlias = System.getenv("KEY_ALIAS") ?: (findProperty("KEY_ALIAS") as String?)
    val releaseKeyPw = System.getenv("KEY_PASSWORD") ?: (findProperty("KEY_PASSWORD") as String?)
    val hasReleaseSigning = releaseKeystore != null && file(releaseKeystore).exists() &&
        !releaseStorePw.isNullOrBlank() && !releaseAlias.isNullOrBlank() && !releaseKeyPw.isNullOrBlank()

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(releaseKeystore!!)
                storePassword = releaseStorePw
                keyAlias = releaseAlias
                keyPassword = releaseKeyPw
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (hasReleaseSigning) signingConfigs.getByName("release") else signingConfigs.getByName("debug")
        }
    }
    if (!hasReleaseSigning) logger.warn("⚠ 未提供签名密钥 B：release 使用 debug 签名，不可作为正式版发布")

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
        // -Xcontext-receivers: 旧名，com.kyant.backdrop 用的是这个语法（context(DelegatableNode)）。
        // -Xcontext-parameters: Kotlin 2.0 起改名后的新名字，本工程内部代码用新语法时启用。
        // 同时给出两个，兼容 kyant 库与本工程自身的写法。
        freeCompilerArgs = listOf("-Xcontext-parameters")
    }

    buildFeatures {
        compose = true
    }
    // 旧版本用 kotlinCompilerExtensionVersion 配 Compose Compiler 版本；
    // Kotlin 2.x 改用 org.jetbrains.kotlin.plugin.compose 插件（在 root build.gradle 声明）。
    // 不再需要 composeOptions 块。

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    // BOM 用 2025.10.00（对应 compose 1.9.0，兼容本工程 compileSdk 35 / AGP 8.7.3）。
    // material3 单独覆盖到 1.5.0-alpha10（基于 compose 1.9.1 构建）：
    // 此版本把 LinearWavyProgressIndicator / CircularWavyProgressIndicator / ExperimentalMaterial3ExpressiveApi
    // 设为公开 API（BOM 默认拉取的 1.4.0 里这些仍是 internal，无法访问）。
    // 注意：不能用 1.5.0-alpha20 —— 它基于 compose 1.12.0-alpha03 构建，会拉入
    // runtime-saveable 1.12.0-alpha03 / navigationevent 1.1.0，要求 compileSdk 37 + AGP 9.1，
    // 与本工程工具链不兼容。local-dream 用的是 alpha20 + AGP 9.1.1 + compileSdk 37 全套，
    // 本工程不具备，故退而求其次用 alpha10（公开 API 与 alpha20 完全一致，仅 compose 基线更低）。
    implementation(platform("androidx.compose:compose-bom:2025.10.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3:1.5.0-alpha10")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.0")
    // Offline ONNX inference
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.18.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // Image loading/decoding helper
    implementation("androidx.exifinterface:exifinterface:1.3.7")

    // Coil for async image loading
    implementation("io.coil-kt:coil-compose:2.7.0")
}