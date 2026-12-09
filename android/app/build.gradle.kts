// AGP 9부터 Kotlin 지원이 내장돼 있어 org.jetbrains.kotlin.android 플러그인은 넣지 않는다.
// 외부 라이브러리 없이 안드로이드 기본 기능(BLE, org.json)만 쓴다.
plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.example.aidetector"
    compileSdk = 37    // 이 PC에 설치된 SDK 플랫폼 (36은 없음)

    defaultConfig {
        applicationId = "com.example.aidetector"
        minSdk = 26        // Android 8.0
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    // Kotlin의 jvmTarget도 이 값을 따른다 (내장 Kotlin 기본 동작)
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}
