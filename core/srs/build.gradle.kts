plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}
android {
    namespace = "app.gaku.srs"
    compileSdk = 36
    defaultConfig { minSdk = 28 }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
kotlin { jvmToolchain(17) }
dependencies {
    api(project(":core:model"))
    api(project(":core:dictionary"))
    api(project(":core:fsrs"))
    implementation(libs.androidx.core)
    implementation(libs.coroutines.core)
    implementation(libs.okhttp)
    implementation(libs.gson)
}
