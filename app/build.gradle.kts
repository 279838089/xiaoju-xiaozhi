plugins {
    id("com.android.application")
}

android {
    namespace = "com.xiaoju.xiaozhi"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.xiaoju.xiaozhi"
        minSdk = 26
        targetSdk = 36
        versionCode = 2
        versionName = "1.1.0"
    }

    buildTypes {
        release {
            // 个人装机 / 侧载用途：release 也使用 debug 签名，保证 assembleRelease 产物可以直接安装。
            // 如果要正式分发，请换成自己的 keystore。
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources.excludes += setOf("META-INF/*.kotlin_module", "META-INF/AL2.0", "META-INF/LGPL2.1")
    }
}

dependencies {
    // WebSocket 客户端
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // 纯 Java 的 Opus 编解码（上行 16kHz 语音帧 / 下行 24kHz TTS 帧）
    implementation("io.github.jaredmdobson:concentus:1.0.2")
}
