package app.univpn.desktop

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Gradle already stops undeclared dependencies; this keeps the declarations themselves honest. */
class ArchitectureTest {
    private val root = Path.of(System.getProperty("univpn.root"))

    private val allowed = mapOf(
        "core/domain" to emptySet(),
        "core/engine-spi" to setOf(":core:domain"),
        "core/platform-spi" to emptySet(),
        "core/application" to setOf(":core:domain", ":core:engine-spi", ":core:platform-spi"),
        "infrastructure/persistence" to setOf(":core:application"),
        "infrastructure/security" to setOf(":core:application", ":platforms:macos", ":platforms:windows"),
        "platforms/linux" to setOf(":core:platform-spi"),
        "platforms/macos" to setOf(":core:platform-spi"),
        "platforms/windows" to setOf(":core:platform-spi"),
        "engines/clients" to setOf(":core:engine-spi", ":core:platform-spi"),
        "engines/macclients" to setOf(":core:engine-spi", ":engines:clients", ":platforms:macos"),
        "engines/networkmanager" to setOf(":core:engine-spi", ":engines:openconnect", ":platforms:linux"),
        "engines/openconnect" to setOf(":core:engine-spi", ":core:platform-spi"),
        "engines/remoteaccess" to setOf(":core:engine-spi", ":platforms:windows"),
        "engines/windowsclients" to setOf(":core:engine-spi", ":engines:clients", ":engines:openconnect", ":platforms:windows"),
        "engines/proxy" to setOf(":core:engine-spi", ":core:platform-spi"),
    )

    private fun sources(folder: String): List<Path> = Files.walk(root.resolve(folder)).use { files ->
        files.filter { it.extension == "kt" || it.extension == "java" }.toList()
    }.also { assertTrue(it.isNotEmpty(), "No sources in $folder") }

    private fun assertNoReference(folder: String, vararg forbidden: String) {
        val found = sources(folder).flatMap { file -> forbidden.filter { it in file.readText() }.map { "${root.relativize(file)}: $it" } }
        assertEquals(emptyList(), found)
    }

    @Test
    fun `modules depend only on what the architecture allows`() = allowed.forEach { (module, expected) ->
        val declared = Regex("project\\(\"(:[^\"]+)\"\\)").findAll(root.resolve(module).resolve("build.gradle.kts").readText())
        assertEquals(expected, declared.map { it.groupValues[1] }.toSet(), module)
    }

    @Test
    fun `core knows nothing about UI, databases or D-Bus`() = listOf("core/domain", "core/application", "core/engine-spi", "core/platform-spi").forEach {
        assertNoReference("$it/src/main", "androidx.compose", "java.sql", "org.freedesktop", "org.koin", "ProcessBuilder", "java.awt")
    }

    @Test
    fun `screens never reach the system directly`() = listOf("screens", "design").forEach {
        assertNoReference(
            "app/src/main/kotlin/app/univpn/desktop/$it",
            "java.sql", "app.univpn.persistence", "app.univpn.security", "app.univpn.platform.linux", "app.univpn.platform.macos", "app.univpn.platform.windows", "org.freedesktop", "ProcessBuilder", "Runtime.getRuntime", "java.nio.file.Files",
        )
    }
}
