plugins { alias(libs.plugins.kotlin.jvm) }
java { toolchain { languageVersion.set(JavaLanguageVersion.of(17)) } }
kotlin { jvmToolchain(17) }

tasks.register<JavaExec>("verifyFsrs") {
    description = "Prints FSRS-7/FSRS-6 reference sequences for comparison with ts-fsrs / py-fsrs."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("app.gaku.fsrs.tools.VerifyKt")
}
