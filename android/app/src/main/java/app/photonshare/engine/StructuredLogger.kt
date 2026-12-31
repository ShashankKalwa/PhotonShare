package app.photonshare.engine

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.Instant

data class LogEntry(
    val ts: String,
    val level: String,
    val component: String,
    val event: String,
    val code: String? = null,
    val transferIdPrefix: String? = null
)

/**
 * Privacy-safe structured logger: never logs file contents, passphrases, QR secrets, or keys.
 */
object StructuredLogger {
    private const val MAX_ENTRIES = 500
    private val entriesList = ArrayDeque<LogEntry>()
    private val _entries = MutableStateFlow<List<LogEntry>>(emptyList())
    val entries: StateFlow<List<LogEntry>> = _entries.asStateFlow()

    @Synchronized
    fun log(
        level: String,
        component: String,
        event: String,
        code: String? = null,
        transferId: String? = null
    ) {
        val entry = LogEntry(
            ts = Instant.now().toString(),
            level = level,
            component = component,
            event = event,
            code = code,
            transferIdPrefix = transferId?.take(8)
        )
        entriesList.addLast(entry)
        if (entriesList.size > MAX_ENTRIES) entriesList.removeFirst()
        _entries.value = entriesList.toList()
        val msg = "[$component] $event${code?.let { " ($it)" } ?: ""}"
        try {
            when (level) {
                "error" -> Log.e("PhotonShare", msg)
                "warn" -> Log.w("PhotonShare", msg)
                else -> Log.i("PhotonShare", msg)
            }
        } catch (_: Throwable) {
            // Safe fallback for pure-JVM unit tests where android.util.Log is unmocked
        }
    }
}
