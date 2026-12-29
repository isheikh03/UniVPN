dependencies {
    api(project(":core:engine-spi"))
    implementation(project(":engines:clients"))
    implementation(project(":platforms:macos"))
    implementation(libs.slf4j.api)
}
