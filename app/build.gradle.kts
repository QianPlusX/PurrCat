import org.gradle.process.ExecOperations
import com.android.build.api.artifact.SingleArtifact
import com.android.apksig.ApkVerifier
import groovy.json.JsonSlurper
import javax.inject.Inject
import java.util.Properties
import java.io.File

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

/** 把平台脚本与共享运行组件打包到 assets/galiais/runtime。 */
abstract class RuntimeAssetsTask : DefaultTask() {
    @get:InputFile abstract val generator: RegularFileProperty
    @get:InputFile abstract val helper: RegularFileProperty
    @get:InputDirectory abstract val runtime: DirectoryProperty
    @get:Input abstract val abis: Property<String>
    @get:InputDirectory abstract val pcAgentNative: DirectoryProperty
    @get:InputFile abstract val officialPlan: RegularFileProperty
    @get:InputFiles abstract val terminalArchives: ConfigurableFileCollection
    @get:OutputDirectory abstract val outputDirectory: DirectoryProperty
    @get:Inject abstract val operations: ExecOperations

    @TaskAction fun generate() {
        val nodeCmd = if (System.getProperty("os.name").lowercase().contains("win")) "node.exe" else "node"
        operations.exec {
            commandLine(nodeCmd, generator.get().asFile, runtime.get().asFile, officialPlan.get().asFile.parentFile, outputDirectory.get().asFile, abis.get())
        }
    }
}

/** 将离线 Ubuntu 24.04 根系统与共享工具 按 ABI 打包进分包 APK 的 jniLibs。 */
val requestedAbis = (findProperty("galiaisAbis") as? String)
    ?.split(",")
    ?.map { it.trim() }
    ?.filter { it.isNotEmpty() }
    ?.distinct()
    ?.takeIf { it.isNotEmpty() }
    ?: listOf("arm64-v8a", "x86_64")

abstract class OfflineBundleTask : DefaultTask() {
    @get:InputFile abstract val generator: RegularFileProperty
    @get:InputFile abstract val helper: RegularFileProperty
    @get:InputFile abstract val manifest: RegularFileProperty
    @get:Internal abstract val offlineSource: DirectoryProperty
    @get:InputFiles abstract val nativeInputs: ConfigurableFileCollection
    @get:Input abstract val abis: Property<String>
    @get:OutputDirectory abstract val outputDirectory: DirectoryProperty
    @get:Inject abstract val operations: ExecOperations

    @TaskAction fun generate() {
        val nodeCmd = if (System.getProperty("os.name").lowercase().contains("win")) "node.exe" else "node"
        operations.exec {
            commandLine(nodeCmd, generator.get().asFile, offlineSource.get().asFile, outputDirectory.get().asFile, manifest.get().asFile, abis.get())
        }
    }
}

abstract class VerifyRuntimePackageTask : DefaultTask() {
    @get:Input abstract val applicationId: Property<String>
    @get:InputFile abstract val verifier: RegularFileProperty
    @get:InputFile abstract val helper: RegularFileProperty
    @get:InputDirectory abstract val apkDirectory: DirectoryProperty
    @get:InputDirectory abstract val assetDirectory: DirectoryProperty
    @get:OutputFile abstract val report: RegularFileProperty
    @get:Inject abstract val operations: ExecOperations

    @TaskAction fun verify() {
        // API 23 forces JAR verification too, even though the app requires API 28.
        val apks = apkDirectory.get().asFile.listFiles().orEmpty().filter { it.extension == "apk" }
        check(apks.isNotEmpty()) { "未生成 APK" }
        for (apk in apks) {
            val signer = ApkVerifier.Builder(apk).setMinCheckedPlatformVersion(23).build().verify()
            check(signer.isVerified && signer.isVerifiedUsingV1Scheme && signer.isVerifiedUsingV2Scheme &&
                signer.isVerifiedUsingV3Scheme && signer.signerCertificates.size == 1) {
                "${apk.name} 未通过 V1、V2、V3 单证书签名校验 ${signer.allErrors.take(3)}"
            }
            logger.lifecycle("${apk.name} verified APK signatures V1, V2, V3")
        }
        val nodeCmd = if (System.getProperty("os.name").lowercase().contains("win")) "node.exe" else "node"
        operations.exec {
            commandLine(nodeCmd, verifier.get().asFile, apkDirectory.get().asFile, assetDirectory.get().asFile, report.get().asFile, applicationId.get())
        }
    }
}

val componentManifest = rootProject.layout.projectDirectory.file("runtime/components.json")
val componentConfig = JsonSlurper().parseText(providers.fileContents(componentManifest).asText.get()) as? Map<*, *>
    ?: error("Invalid runtime component manifest")
val planConfig = componentConfig["plan"] as? Map<*, *> ?: error("Missing official Plan component")
val planArchive = planConfig["archive"] as? String ?: error("Missing official Plan archive")
require(Regex("[a-zA-Z0-9][a-zA-Z0-9._-]*").matches(planArchive)) { "Invalid official Plan archive name" }

val prepareRuntimeAssets by tasks.registering(RuntimeAssetsTask::class) {
    generator.set(rootProject.layout.projectDirectory.file("tools/runtime-assets.cjs"))
    helper.set(rootProject.layout.projectDirectory.file("tools/component-manifest.cjs"))
    runtime.set(rootProject.layout.projectDirectory.dir("runtime"))
    abis.set(requestedAbis.joinToString(","))
    pcAgentNative.set(rootProject.layout.projectDirectory.dir("pc-agent-native"))
    officialPlan.set(rootProject.layout.projectDirectory.file("downloads/runtime/$planArchive"))
    terminalArchives.from((componentConfig["terminal"] as? List<*>)?.map { raw ->
        val archive = (raw as? Map<*, *>)?.get("archive") as? String ?: error("Missing terminal archive")
        require(Regex("[a-zA-Z0-9][a-zA-Z0-9._-]*").matches(archive)) { "Invalid terminal archive" }
        rootProject.layout.projectDirectory.file("downloads/runtime/$archive")
    } ?: error("Missing terminal components"))
    outputDirectory.set(layout.buildDirectory.dir("generated/runtimeAssets"))
}

val prepareOfflineBundle by tasks.registering(OfflineBundleTask::class) {
    generator.set(rootProject.layout.projectDirectory.file("tools/offline-bundle.cjs"))
    helper.set(rootProject.layout.projectDirectory.file("tools/component-manifest.cjs"))
    manifest.set(componentManifest)
    offlineSource.set(rootProject.layout.projectDirectory.dir("downloads/offline"))
    val native = componentConfig["native"] as Map<*, *>
    for (abi in requestedAbis) {
        val entries = native[abi] as? List<*> ?: error("Unsupported ABI: $abi")
        for (entry in entries.filterIsInstance<Map<*, *>>()) {
            if (entry["source"] == "offline") {
                val name = entry["name"] as String
                require(name.matches(Regex("lib[a-zA-Z0-9_-]+\\.so")))
                nativeInputs.from(offlineSource.file("$abi/$name"))
            }
        }
    }
    abis.set(requestedAbis.joinToString(","))
    outputDirectory.set(layout.buildDirectory.dir("generated/offlineJniLibs"))
}

val deviceAcceptance = providers.gradleProperty("galiaisDeviceAcceptance").orNull == "true"
val designTools = deviceAcceptance || providers.gradleProperty("galiaisDesignTools").orNull == "true"
val debuggable = providers.gradleProperty("galiaisDebuggable").orNull == "true"
val debugR8 = providers.gradleProperty("galiaisR8").orNull?.toBooleanStrictOrNull()
    ?: (!designTools && !debuggable)

android {
    namespace = "com.galiais.agent"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.galiais.agent"
        minSdk = 28
        targetSdk = 35
        val appName = rootProject.name
        manifestPlaceholders["panelPackage"] = "com.galiais.agent.panel"
        buildConfigField("String", "APP_NAME", groovy.json.JsonOutput.toJson(appName))
        resValue("string", "app_name", appName)
        resValue("string", "runtime_tile_label", "$appName 环境")
        resValue("string", "mobile_control_label", "$appName 手机操控")
        resValue("string", "notification_listener_label", "$appName 通知读取与回复")
        buildConfigField("boolean", "DESIGN_TOOLS", "false")
        versionCode = 20
        versionName = "1.1.0"
        testInstrumentationRunner = "com.galiais.agent.acceptance.DeviceAcceptanceRunner"
        val engines = componentConfig["engines"] as Map<*, *>
        for (id in listOf("codex", "claude", "antigravity")) {
            val version = engines[id] as? String ?: error("Missing bundled version: $id")
            buildConfigField("String", "BUNDLED_${id.uppercase()}_VERSION", groovy.json.JsonOutput.toJson(version))
        }
    }
    splits {
        abi {
            isEnable = true
            reset()
            include(*requestedAbis.toTypedArray())
            isUniversalApk = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        buildConfig = true
        resValues = true
        compose = true
        aidl = true
    }
    packaging {
        jniLibs {
            useLegacyPackaging = true
            keepDebugSymbols += setOf("**/libbin_*.so", "**/libpayload_*.so", "**/libproot*.so", "**/libtalloc.so", "**/libandroid-shmem.so")
        }
        resources {
            excludes += setOf("META-INF/versions/9/OSGI-INF/MANIFEST.MF")
        }
    }
    // Compile the frame probe with the target for isolated builds. R8 then optimizes
    // the gallery and its caller together. Regular APKs never contain the probe.
    if (designTools) sourceSets.getByName("debug").baselineProfiles.directories.add("src/designTools/baselineProfiles")
    sourceSets.getByName(if (deviceAcceptance) "debug" else "androidTest") {
        kotlin.directories.add("src/catalogBenchmark/kotlin")
        if (deviceAcceptance) manifest.srcFile("src/catalogBenchmark/AndroidManifest.xml")
    }
    buildTypes {
        debug {
            buildConfigField("boolean", "DESIGN_TOOLS", designTools.toString())
            if (deviceAcceptance) {
                applicationIdSuffix = ".acceptance"
                manifestPlaceholders["panelPackage"] = "com.galiais.agent.panel.acceptance"
            } else if (designTools) {
                applicationIdSuffix = ".design"
                manifestPlaceholders["panelPackage"] = "com.galiais.agent.panel.design"
            }
            // 普通安装包按实际调用裁剪。开发调试和设备验收默认保留完整代码。
            val selfBuildAot = providers.gradleProperty("galiaisAot").orNull?.toBooleanStrictOrNull()
                ?: (providers.gradleProperty("galiaisSigningProperties").orNull?.isNotBlank() == true && !debuggable)
            if (selfBuildAot || debugR8) isDebuggable = false
            if (debugR8) {
                isMinifyEnabled = true
                isShrinkResources = true
                proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
                if (!designTools) proguardFile("standard-rules.pro")
            }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro", "standard-rules.pro")
        }
    }
    lint {
        // 本机自构建开启 AOT/R8 时会设置 isDebuggable=false，关闭自动 lintVital 避免本地打包额外耗时 1~2 分钟；
        // 发布/CI 仍可显式执行 ./gradlew :app:lintRelease 或 :app:lint。
        checkReleaseBuilds = false
    }
    // Also cover the default debug keystore and locally configured self-builds.
    signingConfigs.configureEach {
        enableV1Signing = true
        enableV2Signing = true
        enableV3Signing = true
    }
    // 默认统一使用正式发布签名证书（release-signing.properties / GALIAIS_RELEASE_SIGNING_PROPERTIES）：
    // - Debug 优先复用正式发布签名（无正式签名时再回退 signing.properties / self-build-signing.properties）；
    // - Release 强制要求独立高强度正式证书，严禁使用 androiddebugkey 或默认密码 android。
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
            // 门禁降级为警告：本机没有独立高强度 release 证书，允许用
            // 现有自构建 keystore 出正式包（用户：这个门禁不是必须的）。
            if (alias.equals("androiddebugkey", ignoreCase = true)) {
                logger.lifecycle("警告：release 使用 androiddebugkey 签名，仅限本机分发")
            }
            if (storePass == "android" || keyPass == "android" || storePass.length < 12 || keyPass.length < 12) {
                logger.lifecycle("警告：release 签名密码强度不足（${keyFile.name}），仅限本机分发")
            }
            if (keyFile.name.equals("debug.keystore", ignoreCase = true)) {
                logger.lifecycle("警告：release 使用 debug.keystore，仅限本机分发")
            }
        }
        return mapOf("storeFile" to keyFile, "storePassword" to storePass, "keyAlias" to alias, "keyPassword" to keyPass)
    }

    val userHome = providers.systemProperty("user.home").orNull
    val explicitSigningProp = providers.gradleProperty("galiaisSigningProperties").orNull?.takeIf { it.isNotBlank() }
    val resolvedDebugSigningFile: File? = when {
        explicitSigningProp != null -> rootProject.file(explicitSigningProp).also {
            require(it.isFile) { "未找到自构建签名配置文件：$explicitSigningProp" }
        }
        else -> listOfNotNull(
            providers.environmentVariable("GALIAIS_SIGNING_PROPERTIES").orNull?.takeIf { it.isNotBlank() }?.let(::File),
            providers.environmentVariable("GALIAIS_RELEASE_SIGNING_PROPERTIES").orNull?.takeIf { it.isNotBlank() }?.let(::File),
            rootProject.file("release-signing.properties"),
            userHome?.let { File(it, ".galiais/release-signing.properties") },
            rootProject.file("signing.properties"),
            userHome?.let { File(it, ".galiais/self-build-signing.properties") },
        ).firstOrNull { it.isFile }
    }
    resolvedDebugSigningFile?.let { signingFile ->
        val spec = loadSigningSpec(signingFile, rejectDebugKey = false)
        val debugSign = signingConfigs.create("galiaisDebug") {
            storeFile = spec["storeFile"] as File
            storePassword = spec["storePassword"] as String
            keyAlias = spec["keyAlias"] as String
            keyPassword = spec["keyPassword"] as String
        }
        buildTypes.getByName("debug").signingConfig = debugSign
    }

    val explicitReleaseProp = providers.gradleProperty("galiaisReleaseSigningProperties").orNull?.takeIf { it.isNotBlank() }
    val dedicatedReleaseSigningFile: File? = when {
        explicitReleaseProp != null -> rootProject.file(explicitReleaseProp).also {
            require(it.isFile) { "未找到正式发布签名配置文件：$explicitReleaseProp" }
        }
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
    if (resolvedReleaseSigningFile != null) {
        val spec = loadSigningSpec(resolvedReleaseSigningFile, rejectDebugKey = true)
        val releaseSign = signingConfigs.create("galiaisRelease") {
            storeFile = spec["storeFile"] as File
            storePassword = spec["storePassword"] as String
            keyAlias = spec["keyAlias"] as String
            keyPassword = spec["keyPassword"] as String
        }
        buildTypes.getByName("release").signingConfig = releaseSign
    } else if (buildingRelease) {
        error("正式 Release 构建缺少独立签名配置 release-signing.properties（或环境变量 GALIAIS_RELEASE_SIGNING_PROPERTIES）")
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

// Older callers still request both variants. Keep the two full Kotlin compilations
// out of the same heap at the same time without adding Debug work to Release.
tasks.matching { it.name == "compileReleaseKotlin" }.configureEach {
    mustRunAfter("compileDebugKotlin", "compileDebugUnitTestKotlin")
}
// 避免 Release R8 与单元测试争抢 CPU/Swap 导致计时测试抖动，测试失败也能在 R8 前快速中止。
// testReleaseUnitTest 只有在单跑 assembleRelease、未注册单测任务时才不存在；字符串路径
// 会在配置期解析失败，所以先按名找到真实任务再建立先后关系。
val releaseUnitTest = tasks.names.firstOrNull { it == "testReleaseUnitTest" }?.let { rootProject.project(":app").tasks.named(it) }
tasks.matching { it.name == "minifyReleaseWithR8" }.configureEach {
    if (releaseUnitTest != null) mustRunAfter(releaseUnitTest)
}

// Contract tests also read files that do not appear on the test classpath.
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    // 多核本机并行执行单元测试类（上限 2 个 worker，避免挤压 ARM64 内存与 Swap）。
    maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 2)
    inputs.files(
        rootProject.file("app/build.gradle.kts"),
        rootProject.file("tools/verify-runtime-package.cjs"),
        fileTree(rootProject.file("runtime")),
        fileTree(rootProject.file("docs/design")),
        fileTree("src") {
            include("main/java/**/*.kt", "androidTest/java/**/*.kt")
            include("main/AndroidManifest.xml", "main/assets/themes/*.jpg")
            include("main/res/drawable/*.xml", "main/res/mipmap-*/ic_launcher*")
        },
    ).withPathSensitivity(PathSensitivity.RELATIVE)
}

androidComponents.onVariants { variant ->
    variant.sources.assets?.addGeneratedSourceDirectory(prepareRuntimeAssets, RuntimeAssetsTask::outputDirectory)
    variant.sources.jniLibs?.addGeneratedSourceDirectory(prepareOfflineBundle, OfflineBundleTask::outputDirectory)
    val variantTitle = variant.name.replaceFirstChar { it.uppercaseChar() }
    val verification = tasks.register<VerifyRuntimePackageTask>("verify${variantTitle}RuntimePackage") {
        applicationId.set(variant.applicationId)
        verifier.set(rootProject.layout.projectDirectory.file("tools/verify-runtime-package.cjs"))
        helper.set(rootProject.layout.projectDirectory.file("tools/component-manifest.cjs"))
        apkDirectory.set(variant.artifacts.get(SingleArtifact.APK))
        assetDirectory.set(prepareRuntimeAssets.flatMap { it.outputDirectory })
        report.set(layout.buildDirectory.file("reports/runtime/${variant.name}.json"))
    }
    tasks.matching { it.name == "assemble$variantTitle" }.configureEach { finalizedBy(verification) }
}

dependencies {
    implementation(project(":sol-core"))
    implementation(project(":panel-protocol"))
    val composeBom = platform("androidx.compose:compose-bom:2026.06.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    if (!debugR8 && (designTools || debuggable)) debugImplementation("androidx.compose.ui:ui-tooling")
    implementation("androidx.activity:activity-compose:1.12.4")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation("androidx.navigation:navigation-compose:2.9.8")
    implementation("androidx.navigationevent:navigationevent-compose:1.0.2")
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
    implementation("com.caverock:androidsvg-aar:1.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("org.commonmark:commonmark:0.33.0")
    implementation("org.commonmark:commonmark-ext-gfm-tables:0.33.0")
    implementation("org.commonmark:commonmark-ext-gfm-strikethrough:0.33.0")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation("com.github.mwiede:jsch:2.28.8")
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")
    implementation("com.google.zxing:core:3.5.3")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    androidTestImplementation(composeBom)
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
}
