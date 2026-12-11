package app.anikku.desktop.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration

class AccountSyncException(message: String) : Exception(message)

@Serializable
private data class DriveFile(val id: String = "")

@Serializable
private data class FileList(val files: List<DriveFile> = emptyList())

/**
 * Reads and writes the progress document in the hidden app data folder of the signed-in Google
 * account.
 *
 * The folder is private to Anikku: it does not appear in Drive and the granted scope
 * (`drive.appdata`) cannot touch anything else in the account.
 */
class AccountSync(private val accessToken: String) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val http: HttpClient by lazy {
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(20))
            .build()
    }

    /** @return the document stored in the account, or an empty one when nothing was synced yet. */
    fun download(): AccountProgressDocument {
        val fileId = findFileId() ?: return AccountProgressDocument()
        val request = authorized(
            HttpRequest.newBuilder(URI("$FILES_URL/$fileId?alt=media")),
        ).GET().build()
        val body = send(request)
        if (body.isBlank()) return AccountProgressDocument()
        return json.decodeFromString<AccountProgressDocument>(body)
    }

    fun upload(document: AccountProgressDocument) {
        val bytes = json.encodeToString(AccountProgressDocument.serializer(), document).toByteArray()
        val fileId = findFileId() ?: createFile()
        val request = authorized(
            HttpRequest.newBuilder(URI("$UPLOAD_URL/$fileId?uploadType=media")),
        )
            .header("Content-Type", "application/json")
            .method("PATCH", HttpRequest.BodyPublishers.ofByteArray(bytes))
            .build()
        send(request)
    }

    private fun findFileId(): String? {
        val query = URLEncoder.encode("name = '$GOOGLE_PROGRESS_FILE_NAME'", StandardCharsets.UTF_8)
        val request = authorized(
            HttpRequest.newBuilder(
                URI("$FILES_URL?spaces=appDataFolder&pageSize=1&fields=files(id)&q=$query"),
            ),
        ).GET().build()
        return json.decodeFromString<FileList>(send(request)).files.firstOrNull()?.id
    }

    private fun createFile(): String {
        val metadata = """{"name":"$GOOGLE_PROGRESS_FILE_NAME","parents":["appDataFolder"]}"""
        val request = authorized(HttpRequest.newBuilder(URI(FILES_URL)))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(metadata))
            .build()
        val id = json.decodeFromString<DriveFile>(send(request)).id
        if (id.isBlank()) throw AccountSyncException("Google Drive did not create the progress file")
        return id
    }

    private fun authorized(builder: HttpRequest.Builder): HttpRequest.Builder =
        builder.header("Authorization", "Bearer $accessToken")

    private fun send(request: HttpRequest): String {
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        if (response.statusCode() !in 200..299) {
            val reason = runCatching {
                json.parseToJsonElement(response.body()).let { element ->
                    element.toString().take(200)
                }
            }.getOrDefault("")
            throw AccountSyncException("Google Drive answered ${response.statusCode()} $reason")
        }
        return response.body()
    }

    private companion object {
        const val FILES_URL = "https://www.googleapis.com/drive/v3/files"
        const val UPLOAD_URL = "https://www.googleapis.com/upload/drive/v3/files"
    }
}
