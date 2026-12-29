import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension

plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.compose) apply false
}

val catalog = libs

subprojects {
    // ":core" and friends are only folders; real modules have a build file.
    if (!buildFile.exists()) return@subprojects

    group = "app.univpn"
    version = providers.gradleProperty("univpn.version").get()

    apply(plugin = "org.jetbrains.kotlin.jvm")

    extensions.configure<KotlinJvmProjectExtension> {
        jvmToolchain(catalog.versions.jdk.get().toInt())
        compilerOptions { allWarningsAsErrors = true }
    }

    dependencies {
        "testImplementation"(kotlin("test"))
        "testImplementation"(catalog.junit.jupiter)
        "testImplementation"(catalog.coroutines.test)
        "testRuntimeOnly"(catalog.junit.launcher)
    }

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        jvmArgs("--enable-native-access=ALL-UNNAMED", "-Xshare:off")
        testLogging { events("failed", "skipped") }
    }

    // Reproducible archives: no timestamps, stable entry order.
    tasks.withType<AbstractArchiveTask>().configureEach {
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true
    }
}
