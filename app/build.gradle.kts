import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.gradle.api.artifacts.component.ModuleComponentIdentifier

plugins {
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.compose)
}

// Leaves unused classes out of the packages, see packaging/slim.sh. It is only used to build and isn't part of UniVPN.
val slimmer: Configuration by configurations.creating

dependencies {
    slimmer(libs.proguard)
    implementation(project(":core:application"))
    implementation(project(":infrastructure:persistence"))
    implementation(project(":infrastructure:security"))
    implementation(project(":platforms:linux"))
    implementation(project(":platforms:macos"))
    implementation(project(":platforms:windows"))
    implementation(project(":engines:macclients"))
    implementation(project(":engines:networkmanager"))
    implementation(project(":engines:proxy"))
    implementation(project(":engines:remoteaccess"))
    implementation(project(":engines:windowsclients"))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.coroutines.swing)
    implementation(libs.koin.core)
    implementation(libs.logback.classic)

    testImplementation(libs.compose.ui.test)
    testImplementation(libs.junit.launcher)
}

val appVersion = version.toString()

tasks.processResources {
    inputs.property("version", appVersion)
    filesMatching("univpn.properties") { expand("version" to appVersion) }
}

tasks.test {
    systemProperty("univpn.root", rootDir.path)
    systemProperty("univpn.screenshots", layout.buildDirectory.dir("screenshots").get().asFile.path)
    // Rendered offscreen, so tests need no display and never open windows.
    systemProperty("java.awt.headless", "true")
    inputs.files(rootProject.fileTree(".") { include("**/src/main/**/*.kt", "**/build.gradle.kts"); exclude("**/build/**") })
}

compose.desktop {
    application {
        mainClass = "univpn.UniVPN"
        javaHome = javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(libs.versions.jdk.get()) }
            .get().metadata.installationPath.asFile.path
        // A memory dump after a crash would put passwords on the disk.
        jvmArgs("--enable-native-access=ALL-UNNAMED", "-Xmx384m", "-XX:-CreateCoredumpOnCrash")

        nativeDistributions {
            targetFormats(TargetFormat.Deb, TargetFormat.Msi)
            packageName = "UniVPN" // Shown in the application menu.
            packageVersion = appVersion
            description = "Simple, secure VPN client"
            vendor = "UniVPN"
            // java.sql/naming/management: SQLite, Flyway and Logback. security.auth: D-Bus authentication.
            modules("java.sql", "java.naming", "java.management", "jdk.security.auth", "jdk.unsupported")
            // The certificates that Windows trusts. Only a Java for Windows has this module.
            if (System.getProperty("os.name").startsWith("Windows")) modules("jdk.crypto.mscapi")
            linux {
                packageName = "univpn"
                iconFile = rootProject.file("packaging/linux/univpn.png")
                shortcut = true
                menuGroup = "Network"
                appCategory = "net"
            }
            windows {
                iconFile = rootProject.file("packaging/windows/univpn.ico")
                // In Program Files. A folder of the user's own would be the one that holds their data.
                perUserInstall = false
                menu = true
                menuGroup = "UniVPN"
                shortcut = true
                // How Windows knows that a new version replaces the old one. Never change it.
                upgradeUuid = "8b0f7f0e-7b2c-4b52-9a39-5f0f4a1c6d3e"
            }
        }
    }
}

tasks.register<JavaExec>("renderIcon") {
    group = "build setup"
    description = "Redraws the application icon files from the logo. Run it after changing the logo."
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass = "app.univpn.desktop.RenderIconKt"
    javaLauncher = javaToolchains.launcherFor(java.toolchain)
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    args(file("src/main/resources/univpn.png").path, rootProject.file("packaging/linux/univpn.png").path, rootProject.file("packaging/windows/univpn.ico").path, rootProject.file("packaging/macos/univpn.icns").path)
}

tasks.register("labClasspath") {
    group = "verification"
    description = "Writes what scripts/vpn-lab/lab.sh needs to run the lab tests outside of Gradle, and what packaging/slim.sh needs."
    dependsOn(tasks.testClasses)
    val classpath = sourceSets.test.get().runtimeClasspath
    val java = javaToolchains.launcherFor(java.toolchain).map { it.executablePath.asFile.path }
    val target = layout.buildDirectory.dir("lab")
    val slimmerPath: FileCollection = slimmer
    inputs.files(classpath, slimmerPath)
    outputs.dir(target)
    doLast {
        target.get().file("classpath").asFile.writeText(classpath.asPath)
        target.get().file("java").asFile.writeText(java.get())
        target.get().file("slimmer").asFile.writeText(slimmerPath.asPath)
    }
}

tasks.register("listLibraries") {
    group = "verification"
    description = "Writes the libraries that UniVPN ships, for scripts/libraries.py."
    val classpath = configurations.runtimeClasspath.get().incoming
    val names = classpath.resolutionResult.rootComponent.map {
        classpath.resolutionResult.allComponents.mapNotNull { (it.id as? ModuleComponentIdentifier)?.run { "$group:$module:$version" } }.distinct().sorted()
    }
    val jars = classpath.artifacts.resolvedArtifacts.map { all ->
        all.mapNotNull { a -> (a.id.componentIdentifier as? ModuleComponentIdentifier)?.run { "$group:$module:$version\t${a.file}" } }.sorted()
    }
    val target = layout.buildDirectory.dir("libraries")
    inputs.property("names", names)
    inputs.property("jars", jars)
    outputs.dir(target)
    doLast {
        target.get().file("names.txt").asFile.writeText(names.get().joinToString("\n"))
        target.get().file("jars.txt").asFile.writeText(jars.get().joinToString("\n"))
    }
}
