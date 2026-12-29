package app.univpn.desktop

import app.univpn.domain.LogDetail
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.PatternLayout
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.encoder.LayoutWrappingEncoder
import ch.qos.logback.core.rolling.RollingFileAppender
import ch.qos.logback.core.rolling.SizeAndTimeBasedRollingPolicy
import ch.qos.logback.core.util.FileSize
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.nio.file.Path

/** Last line of defence: code must not log secrets, but if a library does, they are masked here. */
object Redactor {
    private const val MASK = "[hidden]"
    private val PEM = Regex("-----BEGIN [A-Z0-9 ]*(PRIVATE KEY|Static key V1)-----.*?(-----END [A-Z0-9 ]*-----|\\z)", RegexOption.DOT_MATCHES_ALL)
    private val WIREGUARD_KEY = Regex("(?<![A-Za-z0-9+/])[A-Za-z0-9+/]{43}=(?![A-Za-z0-9+/=])")
    private val ASSIGNMENT = Regex(
        "(?i)(\"?\\b(?:password|passwd|passphrase|secret|token|psk|private[-_ ]?key|preshared[-_ ]?key|authorization)\"?\\s*[=:]\\s*)(\"[^\"]*\"|'[^']*'|[^\\s,;)}]+)",
    )
    private val URL_LOGIN = Regex("(?<=://)[^/\\s:@]+:[^/\\s@]+(?=@)")

    fun redact(text: String): String = text
        .replace(PEM, MASK)
        .replace(ASSIGNMENT) { it.groupValues[1] + MASK }
        .replace(URL_LOGIN, MASK)
        .replace(WIREGUARD_KEY, MASK)
}

private class RedactingLayout : PatternLayout() {
    override fun doLayout(event: ILoggingEvent): String = Redactor.redact(super.doLayout(event))
}

object Logging {
    private const val PATTERN =
        "time=%d{\"yyyy-MM-dd'T'HH:mm:ss.SSSXXX\"} level=%-5level thread=\"%thread\" logger=%logger{30} msg=\"%msg\" %kvp%n%ex{full}"

    /** Until [start], Logback would print every library's debug messages to the console. */
    fun quiet() {
        (LoggerFactory.getILoggerFactory() as? LoggerContext)?.getLogger(Logger.ROOT_LOGGER_NAME)?.level = Level.OFF
    }

    /** Replaces Logback's console default with rotating files kept for 14 days, at most 20 MB in total. */
    fun start(folder: Path) {
        val context = LoggerFactory.getILoggerFactory() as LoggerContext
        context.reset()
        val file = RollingFileAppender<ILoggingEvent>().apply {
            this.context = context
            name = "file"
            file = folder.resolve("univpn.log").toString()
        }
        file.rollingPolicy = SizeAndTimeBasedRollingPolicy<ILoggingEvent>().apply {
            this.context = context
            setParent(file)
            fileNamePattern = folder.resolve("univpn.%d.%i.log").toString()
            setMaxFileSize(FileSize.valueOf("5MB"))
            setTotalSizeCap(FileSize.valueOf("20MB"))
            maxHistory = 14
            start()
        }
        val layout = RedactingLayout().apply {
            this.context = context
            pattern = PATTERN
            start()
        }
        file.encoder = LayoutWrappingEncoder<ILoggingEvent>().apply {
            this.context = context
            this.layout = layout
            start()
        }
        file.start()
        context.getLogger(Logger.ROOT_LOGGER_NAME).apply {
            level = Level.WARN
            addAppender(file)
        }
        // The SSH library logs every website that can't be reached as an error. The engine reports what matters.
        context.getLogger("net.schmizz").level = Level.OFF
        setDetail(LogDetail.NORMAL)
    }

    /** Only UniVPN's own messages get more detailed. Library debug output could contain message contents. */
    fun setDetail(detail: LogDetail) {
        val context = LoggerFactory.getILoggerFactory() as? LoggerContext ?: return
        context.getLogger("app.univpn").level = if (detail == LogDetail.DETAILED) Level.DEBUG else Level.INFO
    }
}
