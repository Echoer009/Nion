plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("dev.detekt")
}

android {
    namespace = "com.echonion.nion"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.echonion.nion"
        minSdk = 26
        targetSdk = 36
        versionCode = 27
        versionName = "1.0.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // Release 签名配置
    signingConfigs {
        create("release") {
            storeFile = file("nion-release.jks")
            storePassword = "nion2024"
            keyAlias = "nion"
            keyPassword = "nion2024"
        }
    }

    flavorDimensions += "character"

    productFlavors {
        // 标准版 —— 通用 Nion，无内置角色预设
        create("standard") {
            dimension = "character"
        }
        // 类脑娘版 —— 内置类脑娘角色卡、头像、表情包
        create("character") {
            dimension = "character"
            applicationIdSuffix = ".character"
            versionNameSuffix = "-character"
        }
    }

    buildTypes {
        release {
            // 开启 R8 代码压缩 + 资源压缩
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    // 禁用 lint 误报：activity-compose 1.13.0 已包含 Fragment 1.3.0+，
    // 但 lint 无法正确识别传递依赖版本
    lint {
        disable += "InvalidFragmentVersionForActivityResult"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin {
        jvmToolchain(25)
    }

    buildFeatures {
        compose = true
    }
}

detekt {
    // 配置文件路径
    config.setFrom(file("$rootDir/detekt-config.yml"))
    // 构建失败时不阻止编译，只生成报告
    ignoreFailures = true
    // 并行分析
    parallel = true
    // 排除 UniFFI 自动生成的绑定代码
    basePath = layout.projectDirectory.dir("src/main/java")
    source.setFrom(
        files("src/main/java/com")
    )
}

dependencies {
    // Compose BOM
    val composeBom = platform("androidx.compose:compose-bom:2026.05.00")
    implementation(composeBom)

    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.10.0")
    implementation("androidx.activity:activity-compose:1.13.0")

    // Compose UI
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.navigation:navigation-compose:2.9.8")
    implementation("sh.calvin.reorderable:reorderable:3.1.0")

    // Palette —— 播放页从封面位图提取主色，生成动态渐变背景（汽水音乐式取色）
    implementation("androidx.palette:palette-ktx:1.0.0")

    // kotlinx.serialization —— LLM 请求体/对话历史序列化，编译期生成序列化代码，无反射
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")

    // Markdown 渲染 —— JetBrains markdown 解析 + Compose 原生渲染（GFM 表格/任务列表/自动链接）。
    // 0.41.0 是最后一个基于 Kotlin 2.3 构建的版本，更高版本要求 Kotlin 2.4
    implementation("com.mikepenz:multiplatform-markdown-renderer-android:0.41.0")
    implementation("com.mikepenz:multiplatform-markdown-renderer-m3-android:0.41.0")

    // Custom Tabs —— 消息里的链接在 App 内打开（浏览器内核覆盖在当前界面上，关掉即回原处）
    implementation("androidx.browser:browser:1.10.0")

    // OkHttp —— HTTP 客户端，用于 SSE 流式聊天
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // Jsoup —— HTML 解析，用于 DDG 搜索结果抓取
    implementation("org.jsoup:jsoup:1.18.3")

    // tyme4kt —— 农历/公历节日、二十四节气查询，用于 LLM 上下文时间后缀的日期与节日标注
    implementation("cn.6tail:tyme4kt:1.5.0")

    // WorkManager —— 后台提醒任务调度（渐进式循环、LLM 文案生成）
    implementation("androidx.work:work-runtime-ktx:2.10.0")

    // Media3 —— 音乐模块播放器：ExoPlayer 播放内核 + MediaSession 通知栏控制 + UI 组件
    implementation("androidx.media3:media3-exoplayer:1.11.1")
    // SimpleCache 的 DatabaseProvider（缓存索引持久化）在此 artifact；media3-datasource
    // 只以 implementation 依赖它，不透出，需显式声明
    implementation("androidx.media3:media3-database:1.11.1")
    implementation("androidx.media3:media3-session:1.11.1")
    implementation("androidx.media3:media3-ui:1.11.1")

    // Google Play Services Location —— GPS 定位，用于天气功能获取用户位置
    implementation("com.google.android.gms:play-services-location:21.3.0")

    // UniFFI - generated bindings will be included as source
    implementation("net.java.dev.jna:jna:5.16.0@aar")

    // BouncyCastle —— Super Agent 的 Ed25519 / X25519 / HKDF / ChaCha20-Poly1305
    // （minSdk 26 只有 Ed25519，没有系统 X25519 与 ChaCha20-Poly1305）
    implementation("org.bouncycastle:bcprov-jdk18on:1.78.1")

    // CameraX —— 扫码配对页的预览与逐帧分析
    implementation("androidx.camera:camera-core:1.4.2")
    implementation("androidx.camera:camera-camera2:1.4.2")
    implementation("androidx.camera:camera-lifecycle:1.4.2")
    implementation("androidx.camera:camera-view:1.4.2")

    // ML Kit 条码扫描（bundled：模型打包进 App，不依赖 Google Play 服务）
    implementation("com.google.mlkit:barcode-scanning:17.3.0")

    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    testImplementation("junit:junit:4.13.2")
    // 单测里用真实的 org.json（android.jar 里的只是桩）
    testImplementation("org.json:json:20240303")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
    androidTestImplementation(composeBom)
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
}
