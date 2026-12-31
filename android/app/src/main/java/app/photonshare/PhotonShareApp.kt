package app.photonshare

import android.app.Application
import app.photonshare.data.PhotonShareDatabase
import app.photonshare.engine.StructuredLogger
import app.photonshare.protocol.ProtocolConstants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class PhotonShareApp : Application() {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    lateinit var database: PhotonShareDatabase
        private set

    override fun onCreate() {
        super.onCreate()
        app.photonshare.engine.AppPrefs.applyTheme(app.photonshare.engine.AppPrefs.getThemeMode(this))
        database = PhotonShareDatabase.getInstance(this)
        appScope.launch {
            try {
                val cutoff = System.currentTimeMillis() - ProtocolConstants.DEFAULT_SESSION_RETENTION_HOURS * 3600_000L
                val pruned = database.sessionDao().pruneExpired(cutoff)
                if (pruned > 0) {
                    StructuredLogger.log("info", "Storage", "Pruned $pruned expired sessions")
                }
            } catch (t: Throwable) {
                StructuredLogger.log("warn", "Storage", "Prune skipped: ${t.message}")
            }
        }
    }
}
