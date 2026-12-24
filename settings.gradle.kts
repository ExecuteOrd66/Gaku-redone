pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        flatDir { dirs(rootDir.resolve("third_party/mindspore")) }
    }
}
rootProject.name = "GakuRedone"
include(
    ":app",
    ":core:model",
    ":core:ocr",
    ":core:ocr-litert",
    ":core:ocr-mindspore",
    ":core:dictionary",
    ":core:srs",
    ":core:fsrs",
    ":core:tts",
    ":core:ai",
)
