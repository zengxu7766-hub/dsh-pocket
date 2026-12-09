plugins {
    id("com.android.application")
    // AGP 9 自带 Kotlin 编译；这里只需要 Compose 编译器插件。
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.dshpocket.agent"
    compileSdk { version = release(37) }

    defaultConfig {
        applicationId = "com.dshpocket.agent"
        minSdk = 30
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"

        // 只支持 arm64：内置的 proot 运行时与 Ubuntu rootfs 都是 aarch64。
        ndk { abiFilters += "arm64-v8a" }
    }

    androidResources {
        localeFilters += listOf("zh", "en")
    }

    signingConfigs {
        // 正式签名：CI 从 secrets 解码出 keystore 再注入路径。
        //
        // 这里**不**回退到 debug 签名。debug keystore 的口令与别名是公开常识
        // （android / androiddebugkey），任何人在自己的构建机上都能用同包名签一个 APK；
        // 而且它随构建机而变，别人 clone 下来构建的产物无法覆盖安装我们的版本。
        // 公开仓库按「签名不可自证即失败」处理：没有 keystore 就让构建停下来。
        create("release") {
            val path = System.getenv("POCKET_KEYSTORE_PATH")
            val password = System.getenv("POCKET_KEYSTORE_PASSWORD")
            if (!path.isNullOrBlank() && !password.isNullOrBlank() && file(path).exists()) {
                storeFile = file(path)
                storePassword = password
                keyAlias = System.getenv("POCKET_KEY_ALIAS") ?: "pocket"
                keyPassword = System.getenv("POCKET_KEY_PASSWORD") ?: password
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            // 有正式 keystore 就用它；没有则下面 signRelease 会直接报错（见文件末尾）。
            signingConfig = signingConfigs.getByName("release")
            val minify = (project.findProperty("pocket.minify") as String?)?.toBoolean() ?: false
            isMinifyEnabled = minify
            isShrinkResources = minify
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    packaging {
        jniLibs {
            // proot 只能从 nativeLibraryDir 执行（Android 10+ W^X），所以必须解压出来
            useLegacyPackaging = true
            // 内置的 ELF 不能被 strip 改写：proot 的 entry point 与 loader 的固定装载地址都依赖原始字节
            keepDebugSymbols += setOf(
                "**/libproot.so",
                "**/libprootloader.so",
                "**/libtalloc.so",
                "**/libandroidshmem.so",
            )
        }
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "/META-INF/DEPENDENCIES",
                "/META-INF/LICENSE*",
                "/META-INF/NOTICE*",
                "/META-INF/versions/**",
                "META-INF/*.kotlin_module",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        aidl = true
        buildConfig = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.09.00")
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.core:core-splashscreen:1.2.0")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.0")
    implementation("androidx.lifecycle:lifecycle-service:2.11.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.datastore:datastore-preferences:1.2.1")
    implementation("com.squareup.okhttp3:okhttp:5.5.0")
    implementation("org.apache.commons:commons-compress:1.28.0")
    implementation("org.tukaani:xz:1.10")

    // 设备 Shell 桥：通过 Shizuku 拿到 shell/root 身份，让容器里的 agent 能操作手机本体
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")


    debugImplementation("androidx.compose.ui:ui-tooling")

    // 纯逻辑的 JVM 单元测试（解析、配置生成、版本比较、Markdown）
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20260814")
}

/**
 * 签名守卫：Release 构建必须有正式 keystore。
 *
 * 没配置就 fail（而不是悄悄用 debug 签名）——公开仓库里一个用公开密钥签出来的
 * 正式包是不可接受的：任何人能伪造同包名同签名的 APK，且别人的构建产物无法覆盖安装。
 *
 * 本地想快速出个包，用 assembleDebug（applicationId 带 .debug 后缀，与正式包互不干扰）。
 */
tasks.matching { it.name == "validateSigningRelease" || it.name == "packageRelease" }.configureEach {
    doFirst {
        val configured = System.getenv("POCKET_KEYSTORE_PATH")
            ?.takeIf { it.isNotBlank() }
            ?.let { file(it).exists() } == true &&
            !System.getenv("POCKET_KEYSTORE_PASSWORD").isNullOrBlank()
        if (!configured) {
            throw GradleException(
                "Release 构建需要正式签名：请设置 POCKET_KEYSTORE_PATH / POCKET_KEYSTORE_PASSWORD" +
                    "（可选 POCKET_KEY_ALIAS、POCKET_KEY_PASSWORD）。" +
                    "本地调试请改用 ./gradlew :app:assembleDebug。",
            )
        }
    }
}
