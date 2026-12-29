dependencies {
    api(project(":core:engine-spi"))
    implementation(project(":engines:clients"))
    implementation(project(":engines:openconnect"))
    implementation(project(":platforms:windows"))
    implementation(libs.slf4j.api)
}
