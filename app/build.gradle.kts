import com.android.build.api.variant.FilterConfiguration
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.roborazzi)
}

val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

val envKeystoreFile = System.getenv("GAKU_KEYSTORE_FILE")
val hasEnvKeystore = !envKeystoreFile.isNullOrBlank() && file(envKeystoreFile).exists()
val hasReleaseKeystore = keystoreProps.isNotEmpty() || hasEnvKeystore

val nativeCmakeFile = file("../native/gaku-native/CMakeLists.txt")

android {
    namespace = "app.gaku"
    compileSdk = 36
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "app.gaku.reader"
        minSdk = 28
        targetSdk = 36
        versionCode = 205
        versionName = "3.0.0-alpha6"

        if (nativeCmakeFile.exists()) {
            externalNativeBuild {
                cmake {
                    cppFlags += listOf("-std=c++20", "-O3", "-fno-exceptions", "-fno-rtti")
                    arguments += listOf("-DANDROID_STL=c++_shared")
                }
            }
        }
    }

    if (nativeCmakeFile.exists()) {
        externalNativeBuild {
            cmake {
                path = nativeCmakeFile
                version = if (file("/opt/android-sdk/cmake/3.31.6").exists()) "3.31.6" else "3.22.1"
            }
        }
    }

    val defaultReleaseKeystore = rootProject.file("release.jks")
    signingConfigs {
        create("release") {
            if (keystoreProps.isNotEmpty()) {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            } else if (hasEnvKeystore) {
                storeFile = file(envKeystoreFile!!)
                storePassword = System.getenv("GAKU_KEYSTORE_PASSWORD") ?: ""
                keyAlias = System.getenv("GAKU_KEY_ALIAS") ?: ""
                keyPassword = System.getenv("GAKU_KEY_PASSWORD") ?: ""
            } else if (defaultReleaseKeystore.exists()) {
                storeFile = defaultReleaseKeystore
                storePassword = "gakupassword"
                keyAlias = "gaku"
                keyPassword = "gakupassword"
            }
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true
        }
    }

    flavorDimensions += "engine"
    productFlavors {
        create("standard") {
            dimension = "engine"
            buildConfigField("String", "ENGINE", "\"litert-2.5\"")
        }
        create("huawei") {
            dimension = "engine"
            applicationIdSuffix = ".huawei"
            versionNameSuffix = "-huawei"
            buildConfigField("String", "ENGINE", "\"litert-2.5+kirin-npu\"")
        }
    }

    // Device-targeted ABI splits:
    // - standard: arm64-v8a, armeabi-v7a, x86_64, plus universalApk
    // - huawei: filtered to arm64-v8a only via androidComponents below (avoids AGP ndk.abiFilters conflict)
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64")
            isUniversalApk = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.getByName("release")
        }
        debug {
            applicationIdSuffix = ".debug"
        }
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    androidResources {
        noCompress += listOf("tflite", "ms", "gdict", "bin", "gsd")
    }

    packaging {
        resources {
            excludes += listOf("META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/DEPENDENCIES")
        }
        jniLibs {
            useLegacyPackaging = false
            excludes += listOf("**/libmindspore-lite-train*.so")
            pickFirsts += listOf("**/libc++_shared.so")
        }
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            isReturnDefaultValues = true
            all {
                it.systemProperty("robolectric.dependency.repo.url", "https://maven-central.storage-download.googleapis.com/maven2/")
                it.systemProperty("robolectric.dependency.repo.id", "google-mirror")
            }
        }
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}

androidComponents {
    val abiCodes = mapOf(
        "armeabi-v7a" to 1,
        "arm64-v8a" to 2,
        "x86_64" to 3,
    )
    onVariants { variant ->
        val isHuawei = variant.flavorName == "huawei"
        variant.outputs.forEach { output ->
            val abi = output.filters.find { it.filterType == FilterConfiguration.FilterType.ABI }?.identifier
            if (isHuawei && abi != "arm64-v8a") {
                output.enabled.set(false)
            }
            val baseCode = output.versionCode.orNull ?: 201
            val offset = abiCodes[abi] ?: 0
            output.versionCode.set(baseCode * 10 + offset)
        }
    }
}

// Obtainium & GitHub Release standard naming convention:
// - standard: Gaku-v{version}-{abi}.apk / Gaku-v{version}-universal.apk
// - huawei: Gaku-v{version}-huawei-arm64-v8a.apk
android.applicationVariants.all {
    val variant = this
    val isHuawei = variant.flavorName == "huawei"
    val isRelease = variant.buildType.name == "release"
    outputs.all {
        val output = this as? com.android.build.gradle.internal.api.BaseVariantOutputImpl
        val abi = output?.getFilter(com.android.build.OutputFile.ABI) ?: "universal"
        val prefix = if (isHuawei && !variant.versionName.contains("huawei")) "huawei-" else ""
        val buildSuffix = if (isRelease) "" else "-${variant.buildType.name}"
        output?.outputFileName = "Gaku-v${variant.versionName}${buildSuffix}-${prefix}${abi}.apk"
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":core:model"))
    implementation(project(":core:ocr"))
    implementation(project(":core:ocr-litert"))
    implementation(project(":core:dictionary"))
    implementation(project(":core:srs"))
    if (rootProject.file("core/tts/build.gradle.kts").exists()) {
        implementation(project(":core:tts"))
    }
    if (rootProject.file("core/ai/build.gradle.kts").exists()) {
        implementation(project(":core:ai"))
    }
    "huaweiImplementation"(project(":core:ocr-mindspore"))

    implementation(libs.androidx.core)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.preference)
    implementation(libs.androidx.recyclerview)
    implementation(libs.androidx.lifecycle.service)
    implementation(libs.androidx.lifecycle.runtime)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.material)
    implementation(libs.commons.compress)
    implementation(libs.okhttp)
    implementation(libs.work)
    implementation(libs.coroutines.android)

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.roborazzi)
    testImplementation(libs.roborazzi.junit.rule)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
}
