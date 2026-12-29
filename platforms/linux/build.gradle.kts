dependencies {
    api(project(":core:platform-spi"))
    implementation(libs.dbus.core)
    implementation(libs.slf4j.api)
    runtimeOnly(libs.dbus.transport)
}

// Needs the services of a Linux desktop.
tasks.test { onlyIf("the system is Linux") { System.getProperty("os.name") == "Linux" } }
