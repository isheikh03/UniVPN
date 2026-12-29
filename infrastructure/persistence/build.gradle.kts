dependencies {
    api(project(":core:application"))
    implementation(libs.sqlite.jdbc)
    implementation(libs.flyway.core)
    implementation(libs.slf4j.api)
}
