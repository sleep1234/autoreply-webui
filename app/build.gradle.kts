import java.util.TimeZone
import java.text.SimpleDateFormat

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 版本号硬性规则：统一用编译时的 Linux 时间戳。
//   versionCode = Unix 时间戳（秒，天然递增，Int 范围可用到 2038 年）
//   versionName = "yyyyMMddHHmmss" 可读时间戳（便于排查）
// 每次编译自动更新，无需手动改版本号。
val buildUnixTimestamp = System.currentTimeMillis() / 1000L
val buildTimestampStr = SimpleDateFormat("yyyyMMddHHmmss").apply {
    timeZone = TimeZone.getTimeZone("Asia/Shanghai")
}.format(System.currentTimeMillis())

android {
    namespace = "dev.example.autoreply"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.example.autoreply"
        minSdk = 28
        targetSdk = 35
        versionCode = buildUnixTimestamp.toInt()
        versionName = buildTimestampStr
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    // Loader module (Xposed entry + settings UI)
    implementation(project(":loader"))
}