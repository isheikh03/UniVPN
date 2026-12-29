pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
        google()
    }
}

plugins {
    // Downloads the JDK 25 toolchain when the machine does not have one.
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        mavenCentral()
        google()
    }
}

rootProject.name = "univpn"

include(
    ":core:domain",
    ":core:engine-spi",
    ":core:platform-spi",
    ":core:application",
    ":infrastructure:persistence",
    ":infrastructure:security",
    ":platforms:linux",
    ":platforms:macos",
    ":platforms:windows",
    ":engines:clients",
    ":engines:macclients",
    ":engines:networkmanager",
    ":engines:openconnect",
    ":engines:proxy",
    ":engines:remoteaccess",
    ":engines:windowsclients",
    ":app",
)
