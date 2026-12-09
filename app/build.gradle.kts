plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.xiaohei.tv"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.xiaohei.tv"
        // 19 (Android 4.4)：4.4 是国产老盒子/老电视最后一代常见系统。
        // 再往下（4.0~4.3）不覆盖——那批机器没有 TLS 1.2、没有可用的 HLS 解码路径，
        // 强行支持只会得到「能装不能播」。
        // Android 4.3 的兼容包走独立的 legacy18 flavor，不改这里。
        minSdk = 19
        // 33 是兼顾老电视安装器的稳妥值，避免过高 targetSdk 被旧 PackageManager 拒解析
        targetSdk = 33
        // 3.0.1：基于已发版 3.0.0，仅去掉「电影轮播」「地方台」的频道台标
        // 3.0.2：地方台并排第三列，手机 + 电视都启用（借鉴小黑HD的三列展开）
        // 76：修复分组列 width+weight 双设导致面板放宽时左栏二次变宽
        // 77：借鉴小黑HD——焦点落在地方台分组项即展开地区列+频道列；手机点地区即展示对应频道
        // 78：手机地区项获得焦点（触摸第一次点击）即切第三列，不必等第二次 onClick
        // 79：合入本地定制授权门（首次安装输入 4 位授权码 1314，验证后永久放行）
        // 80：去掉卡顿自动刷新/换线与提示；换源面板加「刷新当前线路」；全量台标
        // 81：3.1.0 发版——频道扩充到 345、CCTV-1 增 1080p 线路、列表底部「刷新去广告」
        // 82：3.2.0 发版——频道扩充至 545、体育/地方台/央视线路排序、分组顺序调整
        // 83：3.2.1 发版——合入 FFmpeg 音频软解扩展，修复部分设备（手机/荣耀智慧屏）
        //     播 MPEG-1/2 Audio(mp2) 频道（广东体育/广东珠江等）有画面无声音的问题
        // 84：3.2.2 —— 新增 ViuTV、ViuTVsix 两个香港频道（港澳台分组）
        // 同版本覆盖安装时部分 ROM 会重置应用数据（导致授权标记丢失）。
        // 每次发新包都递增 versionCode，让系统按「升级」处理、保留数据。
        versionCode = 84
        versionName = "3.2.2"
        // 4.4 没有原生 multidex（只有 5.0+ 才有），方法数超 64K 必须靠支持库
        multiDexEnabled = true
        // 捕获器在 MultiDex.install 之前就要用，必须留在主 dex
        multiDexKeepProguard = file("multidex-keep.pro")
    }

    // AGP 8.x 默认不生成 BuildConfig；影视模块开关依赖它
    buildFeatures {
        buildConfig = true
    }

    // 影视模块开关：
    //   debug 包  → 显示（装自己电视做测试）
    //   release 包 → 隐藏（正式发版不出现该模块，入口与 Activity 一起关掉）
    // 需要临时在 release 里验证影视：./gradlew assembleMainstreamRelease -Pmovie=true
    val movieOverride = (project.findProperty("movie") as String?)?.toBoolean()

    // Pioneer U700 等 Android 4.3 电视单独出一个 flavor：
    // mainstream 保持原有全部配置（已适配电视 / 线上版继续用它），
    // 只有 legacy18 降到 API 18，并用该 flavor 专属 manifest 覆盖 Media3 的 minSdk 声明。
    flavorDimensions += "api"
    productFlavors {
        create("mainstream") {
            dimension = "api"
            // 已适配的电视沿用以往的完整 keep 规则，改动零影响
            proguardFiles("proguard-mainstream.pro")
        }
        create("legacy18") {
            dimension = "api"
            minSdk = 18
            // 不用整库 keep：老电视 Dalvik dexopt 对 dex 体积敏感，
            // 依赖库自带的 consumer rules 已经保住反射入口，让 R8 正常瘦身。
        }
        create("legacy16") {
            dimension = "api"
            minSdk = 16
            // Android 4.1 / 4.2（Jelly Bean）：这批机器仍有 MediaCodec（API 16 引入）
            // 和 TLS 1.2，硬解和 https 源都走得通，属于「值得救一把」的最低档。
            // 再往下的 4.0.4 两者皆无，不覆盖——那档只能软解 + TLS1.0，能装不能播。
        }
    }

    signingConfigs {
        // 复用本机 debug 钥匙（与历史版本同签名，支持覆盖更新）；
        // 同时显式开启 v1+v2+v3。老电视（Android < 7）必须 v1 才能安装，
        // 否则会报「解析软件包时出现问题」。正式发布时可换成专用 release keystore。
        create("release") {
            val debugStore = file(System.getProperty("user.home") + "/.android/debug.keystore")
            storeFile = debugStore
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true
        }
    }

    buildTypes {
        debug {
            // 自用测试包：显示影视模块（入口 + Activity 都可用，便于 adb 直接进入）
            buildConfigField("boolean", "MOVIE_ENABLED", "true")
            manifestPlaceholders["movieExported"] = "true"
        }
        release {
            // Android 4.4 / 1GB 老电视：dexopt 阶段对 dex 体积敏感（Dalvik linearalloc
            // 通常只有 5~8MB）。未压缩时主 dex 8.5MB，老机器上容易 dexopt 失败或
            // 「装上打不开」。开 R8 后可压到 3MB 级，且本工程没有反射依赖字段名的
            // 序列化（JSON 全部按字符串 key 显式解析），混淆安全。
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("release")
            // 正式发版：默认隐藏影视模块；-Pmovie=true 可在 release 里临时打开验证
            val enabled = movieOverride ?: false
            buildConfigField("boolean", "MOVIE_ENABLED", enabled.toString())
            manifestPlaceholders["movieExported"] = enabled.toString()
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // 4.4 上没有 java.util.function / java.time 等 Java 8+ API，靠脱糖补齐
        isCoreLibraryDesugaringEnabled = true
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        // 单测里 AdFilter 会调用 android.util.Log，让未 mock 的 Android 方法返回默认值
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    // minSdk 19：4.4 没有原生 multidex，方法数超过 64K 必须靠它
    implementation("androidx.multidex:multidex:2.0.1")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.0.4")
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.4.1")
    // FFmpeg 音频软解扩展（Media3 1.4.1 配套，含 mp2/ac3/eac3 等）。
    // 部分设备（手机、荣耀智慧屏等）的 MediaCodec 不支持 MPEG-1/2 Audio (mp2)，
    // 电信组播源（广东体育/广东珠江等）会「有画面没声音」。此库作为 fallback：
    // 硬解能解仍走硬解，解不了才交给 FFmpeg 软解，不影响正常频道。
    // AAR 自带 minSdk 21 声明，manifest 已用 overrideLibrary 覆盖，运行时仅在 21+ 启用。
    implementation(files("libs/media3-decoder-ffmpeg.aar"))
    // 港澳台有一批 rtmp:// 源（f13h.mine.nu），ExoPlayer 需要这个模块才能解 RTMP/FLV
    implementation("androidx.media3:media3-datasource-rtmp:1.4.1")
    implementation("androidx.media3:media3-ui:1.4.1")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.annotation:annotation:1.9.1")
    implementation("com.github.bumptech.glide:glide:4.16.0")
    // 影视模块「扫码添加源」：电视生成二维码，手机扫码提交片源。
    // ZXing core 是纯 Java、无 Android 框架依赖，API 1 起可用，兼容 4.3/4.4；
    // R8 后增量很小，不影响老电视 dexopt。
    implementation("com.google.zxing:core:3.5.3")
}
