package app.univpn.desktop

import org.junit.platform.engine.TestDescriptor
import org.junit.platform.engine.TestExecutionResult
import org.junit.platform.engine.discovery.DiscoverySelectors.selectClass
import org.junit.platform.launcher.TestExecutionListener
import org.junit.platform.launcher.TestIdentifier
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder
import org.junit.platform.launcher.core.LauncherFactory
import java.security.Security
import kotlin.system.exitProcess

/** Runs the lab tests without Gradle, inside the lab's client. Started by scripts/vpn-lab/lab.sh. Arguments choose tests by name. */
fun main(arguments: Array<String>) {
    Logging.quiet()
    Security.setProperty("networkaddress.cache.negative.ttl", "0") // Like the application.
    Lab.filter = arguments.toList()
    var passed = 0
    var failed = 0
    val request = LauncherDiscoveryRequestBuilder.request()
        .selectors(selectClass(if (Lab.inMachine) LabSstpTest::class.java else LabTest::class.java)).build()
    LauncherFactory.create().execute(request, object : TestExecutionListener {
        private var started = 0L
        override fun executionStarted(test: TestIdentifier) {
            started = System.nanoTime()
        }

        override fun executionFinished(test: TestIdentifier, result: TestExecutionResult) {
            val problem = result.throwable.orElse(null)
            if (test.type == TestDescriptor.Type.CONTAINER && problem == null) return
            if (problem == null) passed++ else failed++
            println("${if (problem == null) "ok    " else "FAILED"} ${test.displayName} (${(System.nanoTime() - started) / 1_000_000_000} s)")
            problem?.stackTraceToString()?.lines()?.filter { "app.univpn" in it || !it.startsWith("\tat") }?.take(14)?.forEach(::println)
        }
    })
    println("$passed passed, $failed failed")
    exitProcess(if (failed == 0 && passed > 0) 0 else 1)
}

object Lab {
    var filter = emptyList<String>()
    val inMachine = System.getenv("UNIVPN_LAB") == "vm"
}
