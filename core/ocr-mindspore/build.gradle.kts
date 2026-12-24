plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}
android {
    namespace = "app.gaku.ocrmindspore"
    compileSdk = 36
    defaultConfig {
        minSdk = 28
        ndk { abiFilters += "arm64-v8a" }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
kotlin { jvmToolchain(17) }
dependencies {
    api(project(":core:ocr"))
    // MindSpore Lite 2.6.0 (Android aarch64, NPU-enabled build) – see third_party/mindspore/README.md
    api(files(rootProject.file("third_party/mindspore/mindspore-lite-java.jar")))
}
