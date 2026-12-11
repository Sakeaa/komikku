import mihon.gradle.Config
import mihon.gradle.getBuildTime
import mihon.gradle.getLatestCommitCount
import mihon.gradle.getLatestCommitSha
import mihon.gradle.tasks.ReplaceShortcutsPlaceholderTask
import org.gradle.api.tasks.Sync
import java.security.MessageDigest
import java.util.Properties

plugins {
    alias(mihonx.plugins.android.application)
    alias(mihonx.plugins.compose)
    alias(mihonx.plugins.spotless)

    kotlin("plugin.parcelize")

    alias(libs.plugins.aboutLibraries)
    alias(libs.plugins.kotlin.serialization)

    id("com.github.ben-manes.versions")
}

if (Config.includeTelemetry) {
    pluginManager.apply {
        apply(libs.plugins.google.services.get().pluginId)
        apply(libs.plugins.firebase.crashlytics.get().pluginId)
    }
}

// KMK -->
val localProperties = Properties().apply {
    val file = layout.settingsDirectory.file("local.properties").asFile
    if (file.exists()) {
        file.inputStream().use(::load)
    }
}

val bundledNcnnSdkDir = layout.settingsDirectory.dir("third_party/ncnn-20260113-android-vulkan").asFile
val isBundleBuild = gradle.startParameter.taskNames.any { it.contains("bundle", ignoreCase = true) }

val ncnnSdkDir = providers.gradleProperty("ncnnSdkDir").orNull
    ?: localProperties.getProperty("ncnn.sdk.dir")
    ?: System.getenv("NCNN_SDK_DIR")
    ?: bundledNcnnSdkDir.takeIf { it.exists() }?.absolutePath

val qnnSdkDir = providers.gradleProperty("qnnSdkDir").orNull
    ?: localProperties.getProperty("qnn.sdk.dir")
    ?: System.getenv("QNN_SDK_ROOT")

val qnnDlcDir = providers.gradleProperty("qnnDlcDir").orNull
    ?: localProperties.getProperty("qnn.dlc.dir")
    ?: System.getenv("QNN_DLC_DIR")

val qnnSdkRoot = qnnSdkDir?.takeIf { it.isNotBlank() }?.let { layout.settingsDirectory.file(it).asFile }
val qnnDlcRoot = qnnDlcDir?.takeIf { it.isNotBlank() }?.let { layout.settingsDirectory.file(it).asFile }
val qnnW8a8DlcDir = providers.gradleProperty("qnnW8a8DlcDir").orNull
    ?: localProperties.getProperty("qnn.w8a8.dlc.dir")
    ?: System.getenv("QNN_W8A8_DLC_DIR")
val qnnW8a8DlcRoot = qnnW8a8DlcDir?.let { layout.settingsDirectory.file(it).asFile }
    ?: qnnDlcRoot?.resolve("../dlc-w8a8")
val qnnW8a8ModelNames = listOf("realesrgan-animevideov3-x2")
val generatedQnnAssetsDir = layout.buildDirectory.dir("generated/qnnAssets")
val generatedQnnJniLibsDir = layout.buildDirectory.dir("generated/qnnJniLibs")
val qnnModelNames = listOf(
    "realesrgan-animevideov3-x2",
    "realesrgan-general-x4v3-x2",
    "realcugan-se-x2-no-denoise",
    "realcugan-se-x2-denoise1x",
    "realcugan-se-x2-denoise2x",
    "realcugan-se-x2-denoise3x",
    "realcugan-se-x2-conservative",
    "realcugan-pro-x2-no-denoise",
    "realcugan-pro-x2-denoise3x",
    "realcugan-pro-x2-conservative",
    "realcugan-pro-x3-no-denoise",
    "realcugan-pro-x3-denoise3x",
    "realcugan-pro-x3-conservative",
    "span-nomosuni-x2",
    "w2xex-photo-small-x2",
)
val stageQnnModels = qnnDlcRoot?.let { dlcRoot ->
    val modelFiles = qnnModelNames.associateWith { dlcRoot.resolve("$it.dlc") } +
        qnnW8a8ModelNames.associate { model ->
            "$model-w8a8" to requireNotNull(qnnW8a8DlcRoot).resolve("$model-w8a8.dlc")
        }
    tasks.register<Sync>("stageQnnModels") {
        modelFiles.forEach { (_, source) ->
            from(source) { into("qnn-models") }
        }
        into(generatedQnnAssetsDir)
        doFirst {
            val missingFiles = modelFiles.filterValues { !it.isFile }.keys
            check(missingFiles.isEmpty()) {
                "QNN FP16/W8A8 DLC inputs are incomplete: ${missingFiles.joinToString()}"
            }
        }
        doLast {
            val entries = modelFiles.entries.joinToString(",\n") { (model, source) ->
                val digest = MessageDigest.getInstance("SHA-256")
                    .digest(source.readBytes())
                    .joinToString("") { "%02x".format(it) }
                "  \"$model\": \"$digest\""
            }
            destinationDir.resolve("qnn-models/manifest.json").writeText("{\n$entries\n}\n")
        }
    }
}
val mediaTekTfliteDir = providers.gradleProperty("mediatekTfliteDir").orNull
    ?: localProperties.getProperty("mediatek.tflite.dir")
    ?: System.getenv("MEDIATEK_TFLITE_DIR")
val generatedMediaTekAssetsDir = layout.buildDirectory.dir("generated/mediatekAssets")
val stageMediaTekModels = mediaTekTfliteDir?.takeIf { it.isNotBlank() }?.let { path ->
    val root = layout.settingsDirectory.file(path).asFile
    val models = qnnModelNames
    tasks.register<Sync>("stageMediaTekModels") {
        models.forEach { model ->
            from(root.resolve("$model.tflite")) { into("litert-models") }
        }
        into(generatedMediaTekAssetsDir)
        doFirst {
            val missing = models.filterNot { root.resolve("$it.tflite").isFile }
            check(missing.isEmpty()) { "MediaTek FP16 models are incomplete: ${missing.joinToString()}" }
        }
        doLast {
            val entries = models.joinToString(",\n") { model ->
                val hash = MessageDigest.getInstance("SHA-256").digest(root.resolve("$model.tflite").readBytes())
                    .joinToString("") { "%02x".format(it) }
                "  \"$model\": \"$hash\""
            }
            destinationDir.resolve("litert-models/manifest.json").writeText("{\n$entries\n}\n")
        }
    }
}
val stageQnnDlcRuntime = qnnSdkRoot?.let { sdkRoot ->
    val libraries = listOf("libQnnModelDlc.so")
    tasks.register<Sync>("stageQnnDlcRuntime") {
        libraries.forEach { from(sdkRoot.resolve("lib/aarch64-android/$it")) }
        into(generatedQnnJniLibsDir.map { it.dir("arm64-v8a") })
        doFirst {
            libraries.forEach { library ->
                check(sdkRoot.resolve("lib/aarch64-android/$library").isFile) {
                    "QNN DLC runtime not found: $library"
                }
            }
        }
    }
}
// KMK <--

android {
    namespace = "eu.kanade.tachiyomi"

    defaultConfig {
        applicationId = "app.komikku"

        versionCode = 82
        versionName = "1.14.2"

        buildConfigField("String", "COMMIT_COUNT", "\"${getLatestCommitCount()}\"")
        buildConfigField("String", "COMMIT_SHA", "\"${getLatestCommitSha()}\"")
        buildConfigField("String", "BUILD_TIME", "\"${getBuildTime(useLatestCommitTime = false)}\"")
        buildConfigField("boolean", "TELEMETRY_INCLUDED", "${Config.includeTelemetry}")
        buildConfigField("boolean", "UPDATER_ENABLED", "${Config.enableUpdater}")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // KMK -->
        externalNativeBuild {
            cmake {
                if (!ncnnSdkDir.isNullOrBlank()) {
                    arguments += "-DNCNN_SDK_DIR=$ncnnSdkDir"
                }
                if (qnnSdkRoot != null) {
                    arguments += "-DQNN_SDK_DIR=${qnnSdkRoot.absolutePath}"
                }
            }
        }
        // KMK <--
    }

    buildTypes {
        val debug = getByName("debug") {
            applicationIdSuffix = ".dev"
            versionNameSuffix = "-${getLatestCommitCount()}"
            isPseudoLocalesEnabled = true
        }
        val release = getByName("release") {
            isMinifyEnabled = Config.enableCodeShrink
            isShrinkResources = Config.enableCodeShrink

            proguardFiles("proguard-android-optimize.txt", "proguard-rules.pro")

            buildConfigField("String", "BUILD_TIME", "\"${getBuildTime(useLatestCommitTime = true)}\"")
        }

        val commonMatchingFallbacks = listOf(release.name)

        create("releaseTest") {
            initWith(release)

            applicationIdSuffix = ".rt"
            isMinifyEnabled = false
            isShrinkResources = false

            matchingFallbacks.addAll(commonMatchingFallbacks)
        }
        create("foss") {
            initWith(release)

            applicationIdSuffix = ".foss"

            matchingFallbacks.addAll(commonMatchingFallbacks)
        }
        create("preview") {
            initWith(release)

            applicationIdSuffix = ".beta"

            versionNameSuffix = debug.versionNameSuffix
            signingConfig = debug.signingConfig

            matchingFallbacks.addAll(commonMatchingFallbacks)

            buildConfigField("String", "BUILD_TIME", "\"${getBuildTime(useLatestCommitTime = false)}\"")
        }
        create("benchmark") {
            initWith(release)

            isDebuggable = false
            isProfileable = true
            versionNameSuffix = "${debug.versionNameSuffix}-benchmark"
            applicationIdSuffix = ".benchmark"

            signingConfig = debug.signingConfig

            matchingFallbacks.addAll(commonMatchingFallbacks)
        }
    }

    sourceSets {
        // KMK -->
        getByName("preview").res.directories.add("src/beta/res")
        if (stageMediaTekModels != null) {
            getByName("main").assets.directories.add(generatedMediaTekAssetsDir.get().asFile.path)
        }
        if (stageQnnModels != null) {
            getByName("main").assets.directories.add(generatedQnnAssetsDir.get().asFile.path)
        }
        if (stageQnnDlcRuntime != null) {
            getByName("main").jniLibs.directories.add(generatedQnnJniLibsDir.get().asFile.path)
        }
        // KMK <--
        getByName("benchmark").res.directories.add("src/debug/res")
    }

    splits {
        abi {
            // KMK -->
            isEnable = !isBundleBuild
            isUniversalApk = !isBundleBuild
            // KMK <--
            reset()
            include("armeabi-v7a", "arm64-v8a", "x86", "x86_64")
        }
    }

    packaging {
        jniLibs {
            // KMK -->
            useLegacyPackaging = true
            excludes += listOf(
                "**/libQnnDsp.so",
                "**/libQnnDspV66Skel.so",
                "**/libQnnDspV66Stub.so",
                "**/libQnnGpu.so",
                "**/libQnnHtpV68Skel.so",
                "**/libQnnHtpV68Stub.so",
            )
            // KMK <--
            keepDebugSymbols += listOf(
                "libandroidx.graphics.path",
                "libarchive-jni",
                "libconscrypt_jni",
                "libimagedecoder",
                "libquickjs",
                "libsqlite3x",
            )
                .map { "**/$it.so" }
        }
        resources {
            excludes += setOf(
                "kotlin-tooling-metadata.json",
                "LICENSE.txt",
                "META-INF/**/*.properties",
                "META-INF/**/LICENSE.txt",
                "META-INF/*.properties",
                "META-INF/*.version",
                "META-INF/INDEX.LIST",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE",
                "META-INF/NOTICE",
                "META-INF/README.md",
            )
        }
    }

    dependenciesInfo {
        includeInApk = Config.includeDependencyInfo
        includeInBundle = Config.includeDependencyInfo
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
        aidl = true
    }

    // KMK -->
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    // KMK <--

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

// KMK -->
if (stageMediaTekModels != null) {
    tasks.matching { it.name.startsWith("merge") && it.name.endsWith("Assets") }.configureEach {
        dependsOn(stageMediaTekModels)
    }
}

if (stageQnnModels != null) {
    tasks.configureEach {
        if (name.startsWith("merge") && name.endsWith("Assets")) {
            dependsOn(stageQnnModels)
        }
    }
}

if (stageQnnDlcRuntime != null) {
    tasks.configureEach {
        if (name.startsWith("merge") && name.endsWith("JniLibFolders")) {
            dependsOn(stageQnnDlcRuntime)
        }
    }
}
// KMK <--

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll(
            "-opt-in=androidx.compose.animation.ExperimentalAnimationApi",
            "-opt-in=androidx.compose.animation.graphics.ExperimentalAnimationGraphicsApi",
            "-opt-in=androidx.compose.foundation.ExperimentalFoundationApi",
            "-opt-in=androidx.compose.foundation.layout.ExperimentalLayoutApi",
            "-opt-in=androidx.compose.material3.ExperimentalMaterial3Api",
            "-opt-in=androidx.compose.material3.ExperimentalMaterial3ExpressiveApi",
            "-opt-in=androidx.compose.ui.ExperimentalComposeUiApi",
            "-opt-in=coil3.annotation.ExperimentalCoilApi",
            "-opt-in=kotlinx.coroutines.ExperimentalCoroutinesApi",
            "-opt-in=kotlinx.coroutines.FlowPreview",
            "-opt-in=kotlinx.coroutines.InternalCoroutinesApi",
            "-opt-in=kotlinx.serialization.ExperimentalSerializationApi",
            "-Xannotation-default-target=param-property",
        )
    }
}

dependencies {
    implementation(projects.i18n)
    // KMK -->
    implementation(projects.i18nKmk)
    // KMK <--
    // SY -->
    implementation(projects.i18nSy)
    // SY <--
    implementation(projects.core.archive)
    implementation(projects.core.common)
    implementation(projects.coreMetadata)
    implementation(projects.sourceApi)
    implementation(projects.sourceLocal)
    implementation(projects.data)
    implementation(projects.domain)
    implementation(projects.presentationCore)
    implementation(projects.presentationWidget)
    implementation(projects.telemetry)

    // Compose
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.materialIcons)
    implementation(libs.androidx.compose.animation)
    implementation(libs.androidx.compose.animationGraphics)
    debugImplementation(libs.androidx.compose.uiTooling)
    implementation(libs.androidx.compose.uiToolingPreview)
    implementation(libs.androidx.compose.uiUtil)
    implementation(libs.androidx.navigationEvent)

    implementation(libs.androidx.interpolator)

    implementation(libs.androidx.paging.runtime)
    implementation(libs.androidx.paging.compose)

    implementation(libs.androidx.sqlite.bundled)

    // SY -->
    implementation(sylibs.sqlcipher)
    // SY <--

    implementation(libs.kotlin.reflect)
    implementation(libs.kotlinx.collections.immutable)

    implementation(libs.bundles.kotlinx.coroutines)

    // AndroidX libraries
    implementation(libs.androidx.annotation)
    implementation(libs.androidx.appCompat)
    implementation(libs.androidx.biometric)
    implementation(libs.androidx.constraintLayout)
    implementation(libs.androidx.core)
    implementation(libs.androidx.coreSplashScreen)
    implementation(libs.androidx.recyclerView)
    implementation(libs.androidx.viewPager)
    implementation(libs.androidx.profileInstaller)

    implementation(libs.bundles.androidx.lifecycle)

    // Job scheduling
    implementation(libs.androidx.work)

    // RxJava
    implementation(libs.rxJava)

    // Networking
    implementation(libs.bundles.okhttp)
    implementation(libs.okio)
    implementation(libs.conscrypt) // TLS 1.3 support for Android < 10

    // Data serialization (JSON, protobuf, xml)
    implementation(libs.bundles.serialization)

    // HTML parser
    implementation(libs.jsoup)

    // Disk
    implementation(libs.diskLruCache)
    implementation(libs.unifile)

    // Preferences
    implementation(libs.androidx.preference)

    // Dependency injection
    implementation(libs.injekt)

    // Image loading
    implementation(libs.bundles.coil)
    implementation(libs.subsamplingScaleImageView) {
        exclude(module = "image-decoder")
    }
    implementation(libs.image.decoder)

    // UI libraries
    implementation(libs.material)
    implementation(libs.flexibleAdapter)
    implementation(libs.photoView)
    implementation(libs.directionalViewPager) {
        exclude(group = "androidx.viewpager", module = "viewpager")
    }
    implementation(libs.composeRichEditor)
    implementation(libs.aboutLibraries.compose)
    implementation(libs.bundles.voyager)
    implementation(libs.composeMaterialMotion)
    implementation(libs.swipe)
    implementation(libs.composeWebview)
    implementation(libs.composeGrid)
    implementation(libs.reorderable)
    implementation(libs.bundles.markdown)
    implementation(libs.materialKolor)

    // KMK -->
    implementation(libs.androidx.palette)
    implementation(libs.haze)
    implementation(libs.composeColorPicker)
    implementation(projects.flagkit)
    // Image upscaling NPU runtimes
    implementation("com.qualcomm.qti:qnn-runtime:2.49.0")
    implementation("com.google.ai.edge.litert:litert:2.3.0")
    implementation("com.google.ai.edge.litert:litert-npu-runtime-mediatek:2.3.0")
    // KMK <--

    // Logging
    implementation(libs.timber)
    implementation(libs.logcat)

    // Shizuku
    implementation(libs.bundles.shizuku)

    // String similarity
    implementation(libs.stringSimilarity)

    // Tests
    testImplementation(libs.bundles.test)
    testRuntimeOnly(libs.junit.platform.launcher)

    // For detecting memory leaks; see https://square.github.io/leakcanary/
    // debugImplementation(libs.leakCanary.android)
    implementation(libs.leakCanary.plumber)

    testImplementation(libs.kotlinx.coroutines.test)

    // SY -->
    // Better logging (EH)
    implementation(sylibs.xlog)

    // RatingBar (SY)
    implementation(sylibs.ratingbar)
    implementation(sylibs.composeRatingbar)

    // Google drive
    implementation(sylibs.google.api.services.drive)

    // ZXing Android Embedded
    implementation(sylibs.zxing.android.embedded)
}

androidComponents {
    onVariants { variant ->
        val resSource = variant.sources.res ?: return@onVariants

        val variantName = variant.name.replaceFirstChar { it.uppercase() }
        val replaceShortcutsPlaceholderTask = tasks.register<ReplaceShortcutsPlaceholderTask>(
            "replace${variantName}ShortcutPlaceholder",
        ) {
            applicationId.set(variant.applicationId)
            shortcutsFile.set(projectDir.resolve("src/main/shortcuts.xml"))
        }
        resSource.addGeneratedSourceDirectory(replaceShortcutsPlaceholderTask) { it.outputDir }
    }

    onVariants(selector().withFlavor("default" to "standard")) {
        // Only excluding in standard flavor because this breaks
        // Layout Inspector's Compose tree
        it.packaging.resources.excludes.add("META-INF/*.version")
    }
}
