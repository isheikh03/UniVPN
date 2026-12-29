dependencies {
    api(project(":core:engine-spi"))
    api(project(":core:platform-spi"))
    implementation(libs.sshj)
    implementation(libs.slf4j.api)
    // sshj uses it for ChaCha20, encrypted PEM keys and current PuTTY keys.
    runtimeOnly(libs.bouncycastle.provider)
    runtimeOnly(libs.bouncycastle.pkix)
}
