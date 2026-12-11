package eu.kanade.tachiyomi.data.desktopsync

import com.google.api.client.http.ByteArrayContent
import com.google.api.services.drive.Drive
import com.google.api.services.drive.model.File
import eu.kanade.domain.sync.SyncPreferences
import eu.kanade.tachiyomi.data.sync.service.GoogleDriveService
import exh.log.xLogD
import exh.log.xLogE
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.domain.history.interactor.GetHistory
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * The progress document both Anikku apps keep in the signed-in Google account.
 *
 * It lives in the hidden Drive app data folder, so it is never visible in the user's Drive and
 * only this app can read it. Phone and desktop write the same file, which is what makes progress
 * follow the account instead of the Wi-Fi network.
 */
@Serializable
data class AccountProgressDocument(
    val version: Int = 1,
    val accountId: String = "",
    val updatedAt: Long = 0L,
    val progress: List<DesktopSync.RemoteProgress> = emptyList(),
)

const val ACCOUNT_PROGRESS_FILE_NAME = "anikku_account_progress.json"

private val WHITESPACE = Regex("""\s+""")

/** Stable key for one episode across devices: normalised series title plus episode number. */
fun accountProgressKey(entry: DesktopSync.RemoteProgress): String =
    entry.series.trim().lowercase().replace(WHITESPACE, " ") + "|" + (entry.episodeNumber ?: -1)

/** Keeps the newest entry per episode, so a late upload never rewinds progress. */
fun mergeAccountProgress(
    existing: List<DesktopSync.RemoteProgress>,
    incoming: List<DesktopSync.RemoteProgress>,
): List<DesktopSync.RemoteProgress> {
    val merged = LinkedHashMap<String, DesktopSync.RemoteProgress>()
    (existing + incoming)
        .filter { it.series.isNotBlank() }
        .forEach { entry ->
            val key = accountProgressKey(entry)
            val current = merged[key]
            if (current == null || entry.updatedAt >= current.updatedAt) {
                merged[key] = entry
            }
        }
    return merged.values.toList()
}

/**
 * Two-way watch-progress sync through the Google account signed in on this phone.
 *
 * Every pass uploads what was watched here and applies what the desktop app watched under the same
 * account. Everything is best effort: being signed out, offline or having no Drive access must
 * never disturb playback, so failures are logged and the phone behaves as before.
 */
class AccountProgressSync(
    private val syncPreferences: SyncPreferences = Injekt.get(),
    private val getHistory: GetHistory = Injekt.get(),
    private val progressApplier: ProgressApplier = ProgressApplier(),
) {
    private val googleDriveService = Injekt.get<GoogleDriveService>()

    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    @Volatile
    private var lastSyncAt = 0L

    /**
     * @param force ignore the throttle, e.g. when the user taps "Sync now".
     * @return how many episodes were updated from the account.
     */
    suspend fun syncNow(force: Boolean = false): Int = withIOContext {
        if (!syncPreferences.googleAccountProgressSync().get()) return@withIOContext 0
        // ANK: signed in is what matters; the account id is only a label in the document, and the
        // userinfo lookup that fills it can fail on a flaky network without blocking sync.
        if (syncPreferences.googleDriveRefreshToken().get().isBlank()) return@withIOContext 0
        val accountId = syncPreferences.googleAccountId().get()

        val now = System.currentTimeMillis()
        if (!force && now - lastSyncAt < MIN_INTERVAL_MS) return@withIOContext 0
        lastSyncAt = now

        val drive = try {
            googleDriveService.refreshToken()
            googleDriveService.driveService
        } catch (e: Exception) {
            xLogE("Account sync: could not reach Google: ${e.message}")
            return@withIOContext 0
        } ?: return@withIOContext 0

        val remote = runCatching { pull(drive) }
            .onFailure { xLogE("Account sync: download failed: ${it.message}") }
            .getOrNull()

        val local = collectLocalProgress()
        val merged = mergeAccountProgress(remote?.progress.orEmpty(), local)
        runCatching {
            push(
                drive,
                AccountProgressDocument(
                    accountId = accountId,
                    updatedAt = now,
                    progress = merged,
                ),
            )
        }.onFailure { xLogE("Account sync: upload failed: ${it.message}") }

        val applied = progressApplier.apply(remote?.progress.orEmpty())
        xLogD("Account sync: %s local, %s remote, %s applied", local.size, remote?.progress?.size ?: 0, applied)
        applied
    }

    /** What this phone watched, in the same shape the desktop app stores. */
    private suspend fun collectLocalProgress(): List<DesktopSync.RemoteProgress> {
        val history = getHistory.subscribe(
            query = "",
            unfinishedManga = null,
            unfinishedChapter = null,
            nonLibraryEntries = null,
        ).first()

        return history.mapNotNull { entry ->
            if (entry.lastPageRead <= 0 && !entry.read) return@mapNotNull null
            val durationSeconds = entry.totalPages
            val positionSeconds = if (entry.read) durationSeconds else entry.lastPageRead
            DesktopSync.RemoteProgress(
                series = entry.title,
                episodeNumber = entry.chapterNumber.toInt().takeIf { entry.chapterNumber >= 0 },
                episodeTitle = "",
                positionMs = positionSeconds * MILLIS_PER_SECOND,
                durationMs = durationSeconds * MILLIS_PER_SECOND,
                watched = entry.read,
                updatedAt = entry.readAt?.time ?: 0L,
            )
        }
    }

    private fun pull(drive: Drive): AccountProgressDocument? {
        val fileId = findFile(drive)?.id ?: return null
        return drive.files().get(fileId).executeMediaAsInputStream().use { input ->
            json.decodeFromString<AccountProgressDocument>(input.readBytes().decodeToString())
        }
    }

    private fun push(drive: Drive, document: AccountProgressDocument) {
        val bytes = json.encodeToString(AccountProgressDocument.serializer(), document).toByteArray()
        if (bytes.isEmpty()) return
        val content = ByteArrayContent(JSON_MIME_TYPE, bytes)

        val existing = findFile(drive)
        if (existing != null) {
            drive.files().update(existing.id, null, content).execute()
        } else {
            val metadata = File().apply {
                name = ACCOUNT_PROGRESS_FILE_NAME
                mimeType = JSON_MIME_TYPE
                parents = listOf("appDataFolder")
            }
            drive.files().create(metadata, content).setFields("id").execute()
        }
    }

    private fun findFile(drive: Drive): File? = drive.files()
        .list()
        .setSpaces("appDataFolder")
        .setQ("name = '$ACCOUNT_PROGRESS_FILE_NAME'")
        .setFields("files(id, name, modifiedTime)")
        .setPageSize(1)
        .execute()
        .files
        ?.firstOrNull()

    private companion object {
        const val MIN_INTERVAL_MS = 60_000L
        const val MILLIS_PER_SECOND = 1_000L
        const val JSON_MIME_TYPE = "application/json"
    }
}
