dependencies {
    api(project(":core:domain"))
    api(project(":core:engine-spi"))
    api(project(":core:platform-spi"))
    api(libs.coroutines.core)
    implementation(libs.slf4j.api)

    testImplementation(libs.mockk)
}
