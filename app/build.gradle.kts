plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "simple.hook.webox"
    compileSdk = 34

    defaultConfig {
        applicationId = "simple.hook.webox"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0"
    }

    buildTypes {
        release {
            // LSPosed 模块通常不开混淆,保证 DexKit/反射所需的类名完整。
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // 个人自用模块:用 debug 签名使 release 产物可直接安装。
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        // DexKit 2.0.7 以 JVM target 11 编译,其 inline 方法要求 bytecode 不低于 11。
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/**",
                "**.kotlin_module",
                "kotlin/**",
                "kotlin-tooling-metadata.json"
            )
        }
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

dependencies {
    // 设置页 UI
    implementation(libs.material)
    implementation(libs.appcompat)

    // 编译期依赖:Xposed API(不打包进 APK)
    compileOnly(libs.xposed)

    // DexKit:按特征字符串动态定位微信内部类/方法(跨版本适配),必须打包进 APK。
    implementation(libs.dexkit)

    // BeanShell:生态插件脚本运行时。stock 2.0b6 在 ART 上定义不了脚本类
    // (生成的 JVM 字节码被 ART 拒绝),故随包带打了 dex 桥补丁的自编译 jar:
    // app/libs/bsh-dexbridge.jar(补丁与构建方法见 tools/bsh-dexbridge/)。
    implementation(files("libs/bsh-dexbridge.jar"))

    // dalvik-dx:dex 桥在运行时把 bsh 生成的 JVM 字节码转成 dex 的现成件
    // (Byte Buddy Android 同款管线),供 plugin/DexClassBridge 使用。
    implementation(libs.dalvikdx)

    // dexmaker:现代设置入口用 ProxyBuilder 在运行时生成微信
    // BaseSettingItem 的子类(见 core/ModernSettingsEntry,WeKit 同款路线)。
    // 其 POM 的 runtime 依赖 dalvik-dx 9.0.0_r3 会被上面的 16.0.1 胜出。
    implementation(libs.dexmaker)
}
