plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}
android {
    namespace = "app.gaku.dictionary"
    compileSdk = 36
    defaultConfig { minSdk = 28 }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    androidResources { noCompress += listOf("gdict", "bin", "gsd") }
    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            isReturnDefaultValues = true
            all { test ->
                val hostLibDir = file("build/host-jni")
                if (hostLibDir.isDirectory) {
                    val existing = System.getProperty("java.library.path").orEmpty()
                    val combined = if (existing.isEmpty()) hostLibDir.absolutePath else "${hostLibDir.absolutePath}:$existing"
                    test.systemProperty("java.library.path", combined)
                }
            }
        }
    }
}
kotlin { jvmToolchain(17) }
dependencies {
    api(project(":core:model"))
    implementation(project(":core:ocr"))
    implementation(libs.androidx.core)
    implementation(libs.coroutines.core)
    implementation(libs.gson)

    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
}
