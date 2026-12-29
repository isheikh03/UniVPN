dependencies {
    api(project(":core:application"))
    implementation(project(":platforms:macos"))
    implementation(project(":platforms:windows"))
    implementation(libs.dbus.core)
    implementation(libs.slf4j.api)
    runtimeOnly(libs.dbus.transport)
}

// Runs the Secret Service tests against a throwaway gnome-keyring on a private D-Bus session.
// The developer's own keyring is never touched. Not part of `check` because it needs Linux tools.
tasks.register<Exec>("keyringTest") {
    group = "verification"
    description = "Tests the vault against an isolated gnome-keyring."
    dependsOn("testClasses")
    val runtimeClasspath = project.the<SourceSetContainer>()["test"].runtimeClasspath
    val launcher = project.the<JavaToolchainService>().launcherFor(project.the<JavaPluginExtension>().toolchain)
    val script = rootProject.file("scripts/isolated-keyring.sh")
    inputs.files(runtimeClasspath, script)
    doFirst {
        commandLine(
            script.path, launcher.get().executablePath.asFile.path, "--enable-native-access=ALL-UNNAMED",
            "-cp", runtimeClasspath.asPath, "app.univpn.security.KeyringSelfTestKt",
        )
    }
}
