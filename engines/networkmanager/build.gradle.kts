dependencies {
    api(project(":core:engine-spi"))
    implementation(project(":platforms:linux"))
    implementation(libs.dbus.core)
    implementation(libs.slf4j.api)
    runtimeOnly(libs.dbus.transport)
}
