import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

val corePackage = "com.galiais.agent"
val deviceAcceptance = providers.gradleProperty("galiaisDeviceAcceptance").orNull?.toBooleanStrictOrNull() == true
val designTools = providers.gradleProperty("galiaisDesignTools").orNull?.toBooleanStrictOrNull() == true
val debugSuffix = when {
    deviceAcceptance -> ".acceptance"
    designTools -> ".design"
    else -> ""
}
val debugR8 = providers.gradleProperty("galiaisR8").orNull?.toBooleanStrictOrNull() == true
val debuggable = providers.gradleProperty("galiaisDebuggable").orNull?.toBooleanStrictOrNull() == true

android {
    namespace = "com.galiais.panel"
    compileSdk = 36
    defaultConfig {
        applicationId = "$corePackage.panel"
        minSdk = 28
        targetSdk = 35
        versionCode = 20
        versionName = "1.1.0"
        manifestPlaceholders["corePackage"] = corePackage
    }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // 本机离线缓存只有 lint 32.5.2，AGP 却要 lint-gradle 32.0.1；关掉
    // lintVital，release 出包不再卡在解析不到的分析任务上。
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
    signingConfigs.configureEach {
        enableV1Signing = true
        enableV2Signing = true
        enableV3Signing = true
    }

    fun loadSigningSpec(signingFile: File, rejectDebugKey: Boolean): Map<String, Any> {
        val values = Properties().apply { signingFile.reader(Charsets.UTF_8).use { load(it) } }
        fun requiredValue(name: String): String = values.getProperty(name)?.takeIf { it.isNotBlank() }
            ?: error("签名配置缺少 $name (${signingFile.absolutePath})")
        val storePass = requiredValue("storePassword")
        val alias = requiredValue("keyAlias")
        val keyPass = requiredValue("keyPassword")
        val keyFile = File(requiredValue("storeFile")).let {
            if (it.isAbsolute) it else File(signingFile.parentFile, it.path)
        }
        require(keyFile.isFile) { "未找到签名密钥文件：${keyFile.absolutePath}" }
        if (rejectDebugKey) {
            // 门禁降级为警告：允许用现有自构建 keystore 出正式包
            // （用户：这个门禁不是必须的）。
            if (alias.equals("androiddebugkey", ignoreCase = true) || keyFile.name.equals("debug.keystore", ignoreCase = true)) {
                logger.lifecycle("警告：release 使用调试/弱签名密钥（${keyFile.name}），仅限本机分发")
            }
            if (storePass == "android" || keyPass == "android" || storePass.length < 12 || keyPass.length < 12) {
                logger.lifecycle("警告：release 签名密码强度不足，仅限本机分发")
            }
        }
        return mapOf("storeFile" to keyFile, "storePassword" to storePass, "keyAlias" to alias, "keyPassword" to keyPass)
    }

    val userHome = providers.systemProperty("user.home").orNull
    val explicitSigningProp = providers.gradleProperty("galiaisSigningProperties").orNull?.takeIf { it.isNotBlank() }
    val resolvedDebugSigningFile: File? = when {
        explicitSigningProp != null -> rootProject.file(explicitSigningProp).takeIf { it.isFile }
        else -> listOfNotNull(
            providers.environmentVariable("GALIAIS_SIGNING_PROPERTIES").orNull?.takeIf { it.isNotBlank() }?.let(::File),
            providers.environmentVariable("GALIAIS_RELEASE_SIGNING_PROPERTIES").orNull?.takeIf { it.isNotBlank() }?.let(::File),
            rootProject.file("release-signing.properties"),
            userHome?.let { File(it, ".galiais/release-signing.properties") },
            rootProject.file("signing.properties"),
            userHome?.let { File(it, ".galiais/self-build-signing.properties") },
        ).firstOrNull { it.isFile }
    }
    val debugSign = resolvedDebugSigningFile?.let { file ->
        val spec = loadSigningSpec(file, rejectDebugKey = false)
        signingConfigs.create("panelDebug") {
            storeFile = spec["storeFile"] as File
            storePassword = spec["storePassword"] as String
            keyAlias = spec["keyAlias"] as String
            keyPassword = spec["keyPassword"] as String
        }
    }

    val explicitReleaseProp = providers.gradleProperty("galiaisReleaseSigningProperties").orNull?.takeIf { it.isNotBlank() }
    val dedicatedReleaseSigningFile: File? = when {
        explicitReleaseProp != null -> rootProject.file(explicitReleaseProp).takeIf { it.isFile }
        else -> listOfNotNull(
            providers.environmentVariable("GALIAIS_RELEASE_SIGNING_PROPERTIES").orNull?.takeIf { it.isNotBlank() }?.let(::File),
            rootProject.file("release-signing.properties"),
            userHome?.let { File(it, ".galiais/release-signing.properties") },
        ).firstOrNull { it.isFile }
    }
    val buildingRelease = gradle.startParameter.taskNames.any { it.contains("Release", ignoreCase = true) }
    val resolvedReleaseSigningFile: File? = dedicatedReleaseSigningFile
        ?: if (buildingRelease) (explicitSigningProp?.let { rootProject.file(it) }?.takeIf { it.isFile }
            ?: resolvedDebugSigningFile) else null
    val releaseSign = resolvedReleaseSigningFile?.let { file ->
        val spec = loadSigningSpec(file, rejectDebugKey = true)
        signingConfigs.create("panelRelease") {
            storeFile = spec["storeFile"] as File
            storePassword = spec["storePassword"] as String
            keyAlias = spec["keyAlias"] as String
            keyPassword = spec["keyPassword"] as String
        }
    }

    buildTypes {
        debug {
            if (debugSign != null) signingConfig = debugSign
            applicationIdSuffix = debugSuffix
            manifestPlaceholders["corePackage"] = corePackage + debugSuffix
            val selfBuildAot = providers.gradleProperty("galiaisAot").orNull?.toBooleanStrictOrNull()
                ?: (explicitSigningProp != null && !debuggable)
            if (selfBuildAot || debugR8) isDebuggable = false
        }
        release {
            if (releaseSign != null) signingConfig = releaseSign
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }
}

dependencies {
    implementation(project(":panel-protocol"))
    implementation(project(":sol-core"))
    implementation(platform("androidx.compose:compose-bom:2026.06.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.activity:activity-compose:1.12.4")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
}
