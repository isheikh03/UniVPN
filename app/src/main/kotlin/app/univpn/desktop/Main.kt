package app.univpn.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.SwingWindow
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.ApplicationScope
import androidx.compose.ui.window.FrameWindowScope
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import app.univpn.application.SettingsService
import app.univpn.application.ports.StorageException
import app.univpn.desktop.design.ButtonKind
import app.univpn.desktop.design.Muted
import app.univpn.desktop.design.Uni
import app.univpn.desktop.design.UniButton
import app.univpn.desktop.design.UniDialog
import app.univpn.desktop.design.UniTheme
import app.univpn.persistence.Database
import app.univpn.persistence.SqliteHistoryRepository
import app.univpn.persistence.SqliteSettingsRepository
import app.univpn.platform.AutostartManager
import app.univpn.platform.UpdateInstaller
import androidx.compose.ui.platform.LocalWindowInfo
import java.awt.Dimension
import java.io.IOException
import java.security.Security
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.system.exitProcess
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.jetbrains.skia.Image
import org.slf4j.LoggerFactory

private val log by lazy { LoggerFactory.getLogger("app.univpn.desktop.Main") }

fun main(arguments: Array<String>) {
    Logging.quiet()
    // Java would remember for 10 seconds that a name can't be found, although a network change can make it work at once.
    Security.setProperty("networkaddress.cache.negative.ttl", "0")
    val host = HostSystem.detect() ?: return stop("This version of UniVPN runs on Linux, Windows and macOS only.")
    host.singleStep(arguments.toList())?.let { exitProcess(it) }
    val paths = try {
        host.paths.prepare()
    } catch (e: IOException) {
        return stop("UniVPN can't write to its data folder: ${e.message}")
    }
    // The SQLite library unpacks itself. The shared /tmp may not allow programs, and belongs to everyone.
    System.setProperty("org.sqlite.tmpdir", "${paths.data}")
    afterUpdate(arguments)
    val lock = InstanceLock.tryAcquire(paths.data) ?: return if (host.openRunning()) Unit else stop("UniVPN is already running. Look for its window in your task switcher.")
    Logging.start(paths.logs)
    lock.removeLeftovers(paths.data)
    Thread.setDefaultUncaughtExceptionHandler { thread, error -> log.error("Uncaught error on {}", thread.name, error) }
    log.atInfo().addKeyValue("version", AppVersion.name).addKeyValue("java", System.getProperty("java.version")).log("UniVPN started")

    try {
        application(exitProcessOnExit = false) { Root(host, paths, hidden = AutostartManager.BACKGROUND in arguments) }
    } catch (e: Throwable) {
        // Without a window, UniVPN must not stay behind unseen and keep the next start from working.
        // An ordinary exit would wait for the window system, which may be what is broken.
        log.error("UniVPN had to stop", e)
        Runtime.getRuntime().halt(1)
    }

    log.info("UniVPN closed")
    lock.release()
    exitProcess(0)
}

/** The old version starts the new one and may need a moment to end. */
private fun afterUpdate(arguments: Array<String>) {
    val old = arguments.getOrNull(arguments.indexOf(UpdateInstaller.AFTER).takeIf { it >= 0 }?.plus(1) ?: return)?.toLongOrNull() ?: return
    try {
        ProcessHandle.of(old).ifPresent { it.onExit().get(30, TimeUnit.SECONDS) }
    } catch (_: TimeoutException) {
        // Then the window of the old one opens.
    }
}

private fun stop(message: String) {
    application { MessageWindow(message) { UniButton("Close", ::exitApplication) } }
}

private sealed interface Startup {
    data class Ready(val database: Database) : Startup
    data class Failed(val message: String) : Startup
}

private fun open(paths: AppPaths): Startup = try {
    Startup.Ready(Database.open(paths.database))
} catch (e: StorageException) {
    log.error("Could not open the database", e)
    Startup.Failed(e.message)
}

@Composable
private fun ApplicationScope.Root(host: HostSystem, paths: AppPaths, hidden: Boolean) {
    var startup by remember { mutableStateOf(open(paths)) }
    when (val current = startup) {
        is Startup.Ready -> MainWindow(host, current.database, paths, hidden)
        is Startup.Failed -> MessageWindow(
            "${current.message}\n\nYour data is in ${paths.data}. Automatic copies, if any, are in its backups folder. " +
                "You can start with empty data; the current file is kept and renamed.",
        ) {
            UniButton("Start with empty data", {
                startup = try {
                    log.warn("Database set aside as {}", Database.setAside(paths.database))
                    open(paths)
                } catch (e: IOException) {
                    Startup.Failed("The damaged file could not be renamed: ${e.message}")
                }
            })
            UniButton("Try again", { startup = open(paths) }, kind = ButtonKind.SECONDARY)
            UniButton("Close", ::exitApplication, kind = ButtonKind.SECONDARY)
        }
    }
}

@Composable
private fun ApplicationScope.MainWindow(host: HostSystem, database: Database, paths: AppPaths, hidden: Boolean) {
    val scope = remember {
        val report = CoroutineExceptionHandler { _, error -> log.error("Unexpected error", error) }
        CoroutineScope(SupervisorJob() + Dispatchers.Main + report)
    }
    val models = remember { AppModels.create(host.module(paths), appModule(database, scope, paths.updates)).also { if (hidden) it.background.startHidden() } }
    DisposableEffect(Unit) {
        onDispose {
            models.shellAccess.close()
            scope.cancel()
            database.close()
        }
    }
    LaunchedEffect(Unit) {
        models.connections.recover()
        models.connections.connectAtStart()
        try {
            SettingsService(SqliteSettingsRepository(database), SqliteHistoryRepository(database)).pruneHistory()
        } catch (e: StorageException) {
            log.warn("Could not remove old history", e)
        }
    }
    val background = models.background
    remember {
        host.fitIn(
            open = { destination ->
                if (destination != null && models.shell.state.value?.settings?.onboardingCompleted == true) models.navigator.open(destination)
                background.open()
            },
            quit = background::quit,
        )
    }
    val state by background.window.collectAsState()
    LaunchedEffect(state.finished) { if (state.finished) exitApplication() }
    RoundedWindow(
        background::closeRequested, DpSize(1140.dp, 780.dp), visible = state.visible && !state.closing,
        onPreviewKeyEvent = { event ->
            models.shell.state.value?.settings?.onboardingCompleted == true && handleShortcut(event, models.navigator::open, background::quit, background::closeRequested, mac = host == MacHost)
        },
    ) {
        window.minimumSize = Dimension(900, 620)
        val focused = LocalWindowInfo.current.isWindowFocused
        LaunchedEffect(focused) { background.focused = focused }
        LaunchedEffect(state.raised) {
            if (state.raised > 0) {
                window.isMinimized = false
                window.toFront()
                window.requestFocus()
            }
        }
        CompositionLocalProvider(LocalHost provides host) { App(models, remember { AwtDesktopActions { window } }, paths.logs) }
        val shell by models.shell.state.collectAsState()
        if (state.asking) UniTheme(shell?.dark == true) {
            val connection by models.connections.state.collectAsState()
            UniDialog(
                if (connection.isActive) "Keep your VPN connected?" else "Keep your internet blocked?", "Keep running", background::keepRunning, background::cancelClosing,
                alternative = (if (connection.isActive) "Disconnect and quit" else "Unblock and quit") to background::quit,
            ) {
                Text("UniVPN can stay in the background after the window closes. If it quits, your traffic uses your normal connection again.")
            }
        }
    }
}

@Composable
private fun ApplicationScope.MessageWindow(message: String, buttons: @Composable () -> Unit) {
    RoundedWindow(::exitApplication, DpSize(560.dp, 320.dp)) {
        UniTheme(dark = false) {
            Column(Modifier.fillMaxSize().background(Uni.colors.background).padding(28.dp), Arrangement.spacedBy(16.dp)) {
                Text("UniVPN can't start", style = Uni.type.title)
                Muted(message, Modifier.weight(1f))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) { buttons() }
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun RoundedWindow(
    onClose: () -> Unit, size: DpSize, visible: Boolean = true, onPreviewKeyEvent: (KeyEvent) -> Boolean = { false },
    content: @Composable FrameWindowScope.() -> Unit,
) = SwingWindow(
    onClose, rememberWindowState(size = size), visible, title = "UniVPN", icon = remember { appIcon() },
    transparent = WindowCorners.supported, onPreviewKeyEvent = onPreviewKeyEvent, init = WindowCorners::prepare,
) { with(WindowCorners) { Shaped { content() } } }

private fun appIcon(): BitmapPainter {
    val bytes = checkNotNull(AppPaths::class.java.getResourceAsStream("/univpn.png")) { "Icon missing" }.use { it.readBytes() }
    return BitmapPainter(Image.makeFromEncoded(bytes).toComposeImageBitmap())
}
