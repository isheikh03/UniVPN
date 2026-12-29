dependencies {
    api(project(":core:engine-spi"))
    implementation(project(":platforms:windows"))
    implementation(libs.slf4j.api)
}
