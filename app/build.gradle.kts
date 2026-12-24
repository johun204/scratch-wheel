plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.johun.scratchwheel"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.johun.scratchwheel"
        minSdk = 34 // 화면 전체 공유만 묻는 MediaProjectionConfig
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin { jvmToolchain(17) }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
