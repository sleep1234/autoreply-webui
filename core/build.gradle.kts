plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "dev.example.autoreply.core"
    compileSdk = 35

    defaultConfig {
        minSdk = 28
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
    // Xposed (compileOnly: provided by framework at runtime)
    compileOnly("de.robv.android.xposed:api:82")

    // DexKit: runtime discovery of WeChat's obfuscated methods
    implementation("org.luckypray:dexkit:2.2.0")

    // JSON + HTTP
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // MMKV (config persistence)
    implementation("com.tencent:mmkv:2.4.2")
}
