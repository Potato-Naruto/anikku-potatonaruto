package eu.kanade.tachiyomi.data.desktopsync

import eu.kanade.domain.sync.SyncPreferences
import exh.log.xLogD
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * Pulls the watch progress made in the Anikku desktop app into the phone's library, so an episode
 * started on the computer shows up here with its resume position.
 *
 * Every failure is ignored: a phone without a desktop nearby must behave exactly like before.
 */
class DesktopProgressSync(
    private val syncPreferences: SyncPreferences = Injekt.get(),
    private val progressApplier: ProgressApplier = ProgressApplier(),
) {
    private val desktopSync = DesktopSync(syncPreferences)

    @Volatile
    private var lastSyncAt = 0L

    /**
     * @param force ignore the throttle, e.g. when the user taps "Sync now".
     * @return how many episodes were updated.
     */
    suspend fun syncNow(force: Boolean = false): Int = withContext(Dispatchers.IO) {
        if (!syncPreferences.desktopSyncEnabled().get()) return@withContext 0
        val now = System.currentTimeMillis()
        if (!force && now - lastSyncAt < MIN_INTERVAL_MS) return@withContext 0
        lastSyncAt = now

        // ANK: with no address configured, find the desktop on this network first.
        if (syncPreferences.desktopSyncHost().get().isBlank()) {
            val port = syncPreferences.desktopSyncPort().get().trim().toIntOrNull()
                ?: DesktopDiscovery.DEFAULT_PORT
            DesktopDiscovery.discover(port = port)
        }
        val remote = desktopSync.fetchDesktopProgress().orEmpty()
        val applied = progressApplier.apply(remote)
        if (applied > 0) xLogD("Desktop sync: applied %s progress entries", applied)
        applied
    }

    private companion object {
        const val MIN_INTERVAL_MS = 60_000L
    }
}
