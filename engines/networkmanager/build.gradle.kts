dependencies {
    api(project(":core:engine-spi"))
    implementation(project(":platforms:linux"))
    implementation(libs.dbus.core)
    implementation(libs.slf4j.api)
    runtimeOnly(libs.dbus.transport)
}

// Needs the services of a Linux desktop.
tasks.test { onlyIf("the system is Linux") { System.getProperty("os.name") == "Linux" } }
