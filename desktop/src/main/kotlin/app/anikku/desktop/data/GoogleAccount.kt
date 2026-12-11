package app.anikku.desktop.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption

/** Name of the progress document kept in the Google account's Drive app data folder. */
const val GOOGLE_PROGRESS_FILE_NAME = "anikku_account_progress.json"

/** The Android app writes the same file, so the shape has to stay compatible. */
@Serializable
data class AccountProgressDocument(
    val version: Int = 1,
    val accountId: String = "",
    val updatedAt: Long = 0L,
    val progress: List<RemoteProgress> = emptyList(),
)

/** Keeps the newest entry per episode, so a late upload never rewinds progress. */
fun mergeAccountProgress(
    existing: List<RemoteProgress>,
    incoming: List<RemoteProgress>,
): List<RemoteProgress> {
    val merged = LinkedHashMap<String, RemoteProgress>()
    (existing + incoming)
        .filter { it.series.isNotBlank() }
        .forEach { entry ->
            val current = merged[entry.key]
            if (current == null || entry.updatedAt >= current.updatedAt) {
                merged[entry.key] = entry
            }
        }
    return merged.values.toList()
}

/** The Google account this machine is signed in with. */
@Serializable
data class GoogleAccount(
    val refreshToken: String = "",
    val accessToken: String = "",
    val expiresAt: Long = 0L,
    val email: String = "",
    val name: String = "",
    val accountId: String = "",
) {
    val signedIn: Boolean
        get() = refreshToken.isNotBlank()
}

/** Stores the account next to the settings file, away from the library data. */
class GoogleAccountStore(
    private val file: Path = defaultFile(),
) {
    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
    }

    fun load(): GoogleAccount = runCatching {
        json.decodeFromString<GoogleAccount>(Files.readString(file))
    }.getOrDefault(GoogleAccount())

    fun save(account: GoogleAccount) {
        runCatching {
            file.parent?.let(Files::createDirectories)
            val temporary = file.resolveSibling("${file.fileName}.tmp")
            Files.writeString(temporary, json.encodeToString(account))
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    fun clear() {
        runCatching { Files.deleteIfExists(file) }
    }

    /** True when an OAuth client is available, either pasted in Settings or downloaded by hand. */
    fun hasClientSecrets(): Boolean = Files.exists(defaultClientSecretsFile())

    /**
     * Writes a Desktop app OAuth client from the client ID and secret shown in Google Cloud, so
     * sign-in does not depend on finding the downloaded JSON file.
     */
    fun saveClientSecrets(clientId: String, clientSecret: String) {
        runCatching {
            val target = defaultClientSecretsFile()
            target.parent?.let(Files::createDirectories)
            val document = buildJsonObject {
                putJsonObject("installed") {
                    put("client_id", clientId)
                    put("client_secret", clientSecret)
                }
            }
            Files.writeString(target, json.encodeToString(document))
        }
    }

    companion object {
        fun defaultFile(): Path = Paths.get(
            System.getProperty("user.home"),
            ".anikku",
            "desktop",
            "google-account.json",
        )

        /**
         * OAuth client for the desktop app.
         *
         * Create an OAuth client of type "Desktop app" in Google Cloud and download its JSON to
         * this location, or copy the `installed` block from the Android build's client_secrets.
         */
        fun defaultClientSecretsFile(): Path = Paths.get(
            System.getProperty("user.home"),
            ".anikku",
            "desktop",
            "client_secrets.json",
        )
    }
}
