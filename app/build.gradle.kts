plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "simple.hook.wahost"
    compileSdk = 34

    defaultConfig {
        applicationId = "simple.hook.wahost"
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

    // BeanShell:WA 插件脚本运行时(原版 2.0b6)。
    // 注意:WA 官方运行时是魔改 BeanShell(支持 lambda / ${} 插值等语法糖),
    // 原版不支持的语法见 README 的兼容性清单。
    implementation(libs.bsh)
}
