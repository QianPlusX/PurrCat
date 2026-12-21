plugins {
    id("com.android.library")
}

android {
    namespace = "com.galiais.bridge"
    compileSdk = 36
    defaultConfig {
        minSdk = 28
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // 本机离线缓存只有 lint 32.5.2，AGP 却要 lint-gradle 32.0.1；该模块无
    // 自定义注解，lintVital/extractAnnotations 对出包无用，关掉。
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}
