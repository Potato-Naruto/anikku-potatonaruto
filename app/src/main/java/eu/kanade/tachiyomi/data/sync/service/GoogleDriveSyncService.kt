package eu.kanade.tachiyomi.data.sync.service

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import androidx.core.net.toUri
import com.google.api.client.auth.oauth2.TokenResponseException
import com.google.api.client.googleapis.auth.oauth2.GoogleClientSecrets
import com.google.api.client.googleapis.auth.oauth2.GoogleCredential
import com.google.api.client.http.InputStreamContent
import com.google.api.client.http.javanet.NetHttpTransport
import com.google.api.client.json.gson.GsonFactory
import com.google.api.services.drive.Drive
import com.google.api.services.drive.model.File
import eu.kanade.domain.sync.SyncPreferences
import eu.kanade.tachiyomi.data.backup.BackupDetector
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.LegacyBackup
import eu.kanade.tachiyomi.ui.setting.track.GoogleDriveLoginActivity
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.protobuf.ProtoBuf
import logcat.LogPriority
import logcat.logcat
import org.json.JSONObject
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR
import tachiyomi.i18n.ank.AMR
import tachiyomi.i18n.sy.SYMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.BindException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

class GoogleDriveSyncService(context: Context, json: Json, syncPreferences: SyncPreferences) : SyncService(
    context,
    json,
    syncPreferences,
) {
    constructor(context: Context) : this(
        context,
        Json {
            encodeDefaults = true
            ignoreUnknownKeys = true
        },
        Injekt.get<SyncPreferences>(),
    )

    enum class DeleteSyncDataStatus {
        NOT_INITIALIZED,
        NO_FILES,
        SUCCESS,
        ERROR,
    }

    private val appName = context.stringResource(MR.strings.app_name)

    private val remoteFileName = "${appName}_sync.proto.gz"

    private val googleDriveService = GoogleDriveService(context)

    private val protoBuf: ProtoBuf = Injekt.get()

    override suspend fun doSync(syncData: SyncData): Backup? {
        beforeSync()

        try {
            val remoteSData = pullSyncData()

            if (remoteSData != null) {
                // Get local unique device ID
                val localDeviceId = syncPreferences.uniqueDeviceID()
                val lastSyncDeviceId = remoteSData.deviceId

                // Log the device IDs
                logcat(LogPriority.DEBUG, "SyncService") {
                    "Local device ID: $localDeviceId, Last sync device ID: $lastSyncDeviceId"
                }

                // check if the last sync was done by the same device if so overwrite the remote data with the local data
                return if (lastSyncDeviceId == localDeviceId) {
                    pushSyncData(syncData)
                    syncData.backup
                } else {
                    // Merge the local and remote sync data
                    val mergedSyncData = mergeSyncData(syncData, remoteSData)
                    pushSyncData(mergedSyncData)
                    mergedSyncData.backup
                }
            }

            pushSyncData(syncData)
            return syncData.backup
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, "SyncService") { "Error syncing: ${e.message}" }
            return null
        }
    }

    private suspend fun beforeSync() {
        googleDriveService.refreshToken()
    }

    private fun pullSyncData(): SyncData? {
        val drive = googleDriveService.driveService
            ?: throw Exception(context.stringResource(SYMR.strings.google_drive_not_signed_in))

        val fileList = getAppDataFileList(drive)
        if (fileList.isEmpty()) {
            logcat(LogPriority.INFO) { "No files found in app data" }
            return null
        }

        val gdriveFileId = fileList[0].id
        logcat(LogPriority.DEBUG) { "Google Drive File ID: $gdriveFileId" }

        try {
            drive.files().get(gdriveFileId).executeMediaAsInputStream().use { inputStream ->
                GZIPInputStream(inputStream).use { gzipInputStream ->
                    val byteArray = gzipInputStream.readBytes()
                    // ANK -->
                    val backup = if (BackupDetector.isLegacyBackup(byteArray)) {
                        protoBuf.decodeFromByteArray(LegacyBackup.serializer(), byteArray)
                            .toBackup()
                    } else {
                        protoBuf.decodeFromByteArray(Backup.serializer(), byteArray)
                    }
                    // ANK <--
                    val deviceId = fileList[0].appProperties["deviceId"] ?: ""
                    return SyncData(deviceId = deviceId, backup = backup)
                }
            }
            // ANK -->
        } catch (e: SerializationException) {
            val errMsg = context.stringResource(MR.strings.invalid_backup_file_unknown)
            logcat(LogPriority.ERROR, throwable = e) { errMsg }
            throw IOException(errMsg)
            // ANK <--
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, throwable = e) { "Error downloading file" }
            throw Exception("Failed to download sync data: ${e.message}", e)
        }
    }

    private suspend fun pushSyncData(syncData: SyncData) {
        val drive = googleDriveService.driveService
            ?: throw Exception(context.stringResource(SYMR.strings.google_drive_not_signed_in))

        val fileList = getAppDataFileList(drive)
        val backup = syncData.backup ?: return

        val byteArray = protoBuf.encodeToByteArray(Backup.serializer(), backup)
        if (byteArray.isEmpty()) {
            throw IllegalStateException(context.stringResource(MR.strings.empty_backup_error))
        }

        PipedOutputStream().use { pos ->
            PipedInputStream(pos).use { pis ->
                withIOContext {
                    launch {
                        GZIPOutputStream(pos).use { gzipOutputStream ->
                            gzipOutputStream.write(byteArray)
                        }
                    }

                    val mediaContent = InputStreamContent("application/octet-stream", pis)

                    if (fileList.isNotEmpty()) {
                        val fileId = fileList[0].id
                        val fileMetadata = File().apply {
                            name = remoteFileName
                            mimeType = "application/octet-stream"
                            appProperties = mapOf("deviceId" to syncData.deviceId)
                        }
                        drive.files().update(fileId, fileMetadata, mediaContent).execute()
                        logcat(LogPriority.DEBUG) {
                            "Updated existing sync data file in Google Drive with file ID: $fileId"
                        }
                    } else {
                        val fileMetadata = File().apply {
                            name = remoteFileName
                            mimeType = "application/octet-stream"
                            parents = listOf("appDataFolder")
                            appProperties = mapOf("deviceId" to syncData.deviceId)
                        }
                        val uploadedFile = drive.files().create(fileMetadata, mediaContent)
                            .setFields("id")
                            .execute()
                        logcat(LogPriority.DEBUG) {
                            "Created new sync data file in Google Drive with file ID: ${uploadedFile.id}"
                        }
                    }
                }
            }
        }
    }

    private fun getAppDataFileList(drive: Drive): MutableList<File> {
        try {
            // Search for the existing file by name in the appData folder
            val query = "mimeType='application/x-gzip' and name = '$remoteFileName'"
            val fileList = drive.files()
                .list()
                .setSpaces("appDataFolder")
                .setQ(query)
                .setFields("files(id, name, createdTime, appProperties)")
                .execute()
                .files
            logcat { "AppData folder file list: $fileList" }

            return fileList
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, throwable = e) { "Error no sync data found in appData folder" }
            return mutableListOf()
        }
    }

    suspend fun deleteSyncDataFromGoogleDrive(): DeleteSyncDataStatus {
        val drive = googleDriveService.driveService

        if (drive == null) {
            logcat(LogPriority.ERROR) { "Google Drive service not initialized" }
            return DeleteSyncDataStatus.NOT_INITIALIZED
        }
        googleDriveService.refreshToken()

        return withIOContext {
            try {
                val appDataFileList = getAppDataFileList(drive)

                if (appDataFileList.isEmpty()) {
                    this@GoogleDriveSyncService
                        .logcat(LogPriority.DEBUG) { "No sync data file found in appData folder of Google Drive" }
                    DeleteSyncDataStatus.NO_FILES
                } else {
                    for (file in appDataFileList) {
                        drive.files().delete(file.id).execute()
                        this@GoogleDriveSyncService.logcat(
                            LogPriority.DEBUG,
                        ) { "Deleted sync data file in appData folder of Google Drive with file ID: ${file.id}" }
                    }
                    DeleteSyncDataStatus.SUCCESS
                }
            } catch (e: Exception) {
                this@GoogleDriveSyncService.logcat(LogPriority.ERROR, throwable = e) {
                    "Error occurred while interacting with Google Drive"
                }
                DeleteSyncDataStatus.ERROR
            }
        }
    }
}

class GoogleDriveService(private val context: Context) {
    var driveService: Drive? = null
    companion object {
        /**
         * ANK: Google rejects a custom-scheme redirect that is not the reverse client ID for
         * Android OAuth clients ("redirect_uri_mismatch"), so the scheme has to be derived from
         * the configured client. The client also needs "Custom URI scheme" enabled in its
         * Advanced Settings in the Cloud Console, otherwise Google answers "invalid_request".
         */
        fun redirectUri(clientId: String): String =
            "com.googleusercontent.apps.${clientId.substringBefore(".apps.googleusercontent.com")}:/oauth2redirect"

        /**
         * ANK: fallback redirect for builds that carry a "web" OAuth client in
         * client_secrets.json. Google accepts a loopback address for Web clients without the
         * "Custom URI scheme" toggle that Android clients need, so this path works even when
         * that toggle is unavailable. The address must be registered in the Cloud Console as
         * an authorized redirect URI of that Web client.
         */
        private const val LOOPBACK_PORT = 8130
        private const val LOOPBACK_PATH = "/oauth2redirect"
        fun loopbackRedirectUri(): String = "http://127.0.0.1:$LOOPBACK_PORT$LOOPBACK_PATH"

        // ANK: how long the phone waits for the browser to come back on the loopback address.
        private const val LOOPBACK_TIMEOUT_MS = 5 * 60 * 1000L

        private const val LOOPBACK_DONE_HTML = "<!doctype html><html><head>" +
            "<meta name=\"viewport\" content=\"width=device-width\"><title>Anikku</title></head>" +
            "<body style=\"font-family:sans-serif;text-align:center;padding:48px\">" +
            "<h2>Signed in</h2><p>You can close this tab and return to Anikku.</p></body></html>"

        // ANK: OAuth client used for Google Drive sign-in.
        private const val CLIENT_SECRETS_ASSET = "client_secrets.json"

        // ANK: identifies the account, so the phone and the desktop app can recognise each other.
        private const val USERINFO_URL = "https://openidconnect.googleapis.com/v1/userinfo"
        private const val HTTP_TIMEOUT_MS = 10_000

        // ANK: the installed-app flow. Google does not require a client secret for Android
        // OAuth clients, so the request below only sends one when the build has one.
        private const val AUTH_URL = "https://accounts.google.com/o/oauth2/v2/auth"
        private const val TOKEN_URL = "https://oauth2.googleapis.com/token"
        // ANK: everything lives in the private app data folder, so `drive.appdata` alone is
        // enough. Asking for `drive.file` as well made Google treat the app as using a sensitive
        // scope and refuse sign-in until it completed verification.
        private const val AUTH_SCOPES = "openid email profile " +
            "https://www.googleapis.com/auth/drive.appdata"
    }
    private val syncPreferences = Injekt.get<SyncPreferences>()

    init {
        initGoogleDriveService()
    }

    /**
     * Initializes the Google Drive service by obtaining the access token and refresh token from the SyncPreferences
     * and setting up the service using the obtained tokens.
     */
    private fun initGoogleDriveService() {
        val accessToken = syncPreferences.googleDriveAccessToken().get()
        val refreshToken = syncPreferences.googleDriveRefreshToken().get()

        if (accessToken == "" || refreshToken == "") {
            driveService = null
            return
        }

        setupGoogleDriveService(accessToken, refreshToken)
    }

    /**
     * ANK: loads the OAuth client configuration for Google Drive.
     * Throws a readable error instead of a raw FileNotFoundException when the asset is missing
     * from the build (which previously crashed the settings screen when tapping "Sign in").
     *
     * The client secret is optional: Google documents it as not applicable to Android clients, so
     * a client_secrets.json with only a client_id is enough. When the file does contain one it is
     * sent with the token request, which also keeps Desktop/Web client types working.
     */
    private fun loadClientSecrets(): GoogleClientSecrets {
        return try {
            context.assets.open(CLIENT_SECRETS_ASSET).use { input ->
                GoogleClientSecrets.load(GsonFactory.getDefaultInstance(), input.reader())
            }
        } catch (e: IOException) {
            throw IllegalStateException(
                context.stringResource(AMR.strings.google_drive_not_configured),
                e,
            )
        }
    }

    /** ANK: the OAuth client actually used for sign-in, with the matching redirect URI. */
    private data class OAuthClient(
        val clientId: String,
        val clientSecret: String?,
        val redirectUri: String,
    )

    /**
     * ANK: reads an optional "web" client from client_secrets.json.
     *
     * Returns null unless the file carries a usable Web client, so builds that only ship the
     * Android client keep using the reverse-client-ID scheme and nothing changes for them.
     */
    private fun loadWebClient(): OAuthClient? {
        return try {
            val text = context.assets.open(CLIENT_SECRETS_ASSET).use { it.readBytes().decodeToString() }
            val web = JSONObject(text).optJSONObject("web") ?: return null
            val clientId = web.optString("client_id").trim()
            val clientSecret = web.optString("client_secret").trim()
            if (!clientId.endsWith(".apps.googleusercontent.com") || clientSecret.isBlank()) {
                null
            } else {
                OAuthClient(clientId, clientSecret, loopbackRedirectUri())
            }
        } catch (e: Exception) {
            logcat(LogPriority.DEBUG, throwable = e) { "No Web OAuth client configured" }
            null
        }
    }

    /** ANK: the Web client when one is configured, otherwise the Android client. */
    private fun oauthClient(): OAuthClient {
        loadWebClient()?.let { return it }

        // ANK: the deleted Android client is no longer shipped, so a build that has neither
        // client cannot sign in at all. Say that instead of crashing on a null client.
        val installed = loadClientSecrets().installed
            ?: throw IllegalStateException(context.stringResource(AMR.strings.google_drive_not_configured))
        return OAuthClient(
            clientId = installed.clientId,
            clientSecret = installed.clientSecret?.takeIf { it.isNotBlank() },
            redirectUri = redirectUri(installed.clientId),
        )
    }

    /**
     * ANK: turns Google's OAuth error into something the user can act on.
     *
     * `deleted_client` means the OAuth client baked into this build was removed in the Cloud
     * Console. Google then refuses both the consent screen and the token exchange, and no account,
     * test-user or consent-screen change can fix it: only a new client in client_secrets.json can.
     */
    internal fun describeOAuthError(error: String, description: String?): String {
        val text = "$error ${description.orEmpty()}".lowercase()
        return if (
            "deleted_client" in text ||
            "has been deleted" in text ||
            "was deleted" in text
        ) {
            context.stringResource(AMR.strings.google_drive_client_deleted)
        } else {
            description?.takeIf { it.isNotBlank() } ?: error
        }
    }

    /** True when sign-in has to go through the loopback address instead of a custom scheme. */
    fun usesLoopbackRedirect(): Boolean = loadWebClient() != null

    /**
     * ANK: waits for Google's redirect on 127.0.0.1 and returns its query string
     * ("code=..." or "error=..."), or null when the browser never came back in time.
     *
     * Call from a background thread: it blocks until the browser hits the loopback address.
     */
    fun awaitLoopbackRedirect(timeoutMs: Long = LOOPBACK_TIMEOUT_MS): String? {
        val server = ServerSocket()
        try {
            server.reuseAddress = true
            server.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), LOOPBACK_PORT))
            server.soTimeout = timeoutMs.toInt()
            pendingLoopback = server

            while (true) {
                val socket = try {
                    server.accept()
                } catch (e: SocketTimeoutException) {
                    return null
                } catch (e: SocketException) {
                    // ANK: closed by cancelLoopbackWait(), e.g. when the user came back from the
                    // browser without finishing sign-in.
                    return null
                }

                socket.use { connection ->
                    val query = runCatching { readRedirectQuery(connection) }.getOrNull()
                    if (query != null) return query
                }
            }
        } catch (e: BindException) {
            throw IllegalStateException(context.stringResource(AMR.strings.google_drive_login_port_busy), e)
        } finally {
            pendingLoopback = null
            runCatching { server.close() }
        }
    }

    /**
     * ANK: stops a pending [awaitLoopbackRedirect] right away instead of letting it sit until the
     * timeout, and frees the port for the next attempt.
     */
    fun cancelLoopbackWait() {
        val server = pendingLoopback
        pendingLoopback = null
        runCatching { server?.close() }
    }

    /** ANK: the listener currently waiting for the browser, so it can be stopped early. */
    @Volatile
    private var pendingLoopback: ServerSocket? = null

    /** Handles one request to the loopback address; returns the query only for the redirect path. */
    private fun readRedirectQuery(socket: Socket): String? {
        socket.soTimeout = HTTP_TIMEOUT_MS
        val requestLine = socket.getInputStream().bufferedReader().readLine() ?: return null
        val target = requestLine.split(' ').getOrNull(1) ?: return null
        val uri = Uri.parse("http://127.0.0.1$target")

        if (uri.path != LOOPBACK_PATH) {
            // Browsers ask for /favicon.ico and similar; keep listening for the real redirect.
            writeHtml(socket, 404, "<!doctype html><html><body>Not found</body></html>")
            return null
        }

        writeHtml(socket, 200, LOOPBACK_DONE_HTML)
        return uri.encodedQuery
    }

    private fun writeHtml(socket: Socket, status: Int, html: String) {
        val body = html.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 $status ${if (status == 200) "OK" else "Not Found"}\r\n" +
            "Content-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "Connection: close\r\n\r\n"
        socket.getOutputStream().apply {
            write(header.toByteArray(Charsets.UTF_8))
            write(body)
            flush()
        }
    }

    /** PKCE: a random verifier, kept until the redirect comes back with the code. */
    private fun newCodeVerifier(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    }

    private fun codeChallenge(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
        return Base64.encodeToString(digest, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    }

    private fun formBody(values: List<Pair<String, String>>): String = values.joinToString("&") { (key, value) ->
        "$key=${URLEncoder.encode(value, "UTF-8")}"
    }

    private data class TokenResult(val accessToken: String, val refreshToken: String)

    /**
     * ANK: exchanges the authorization code for tokens.
     *
     * Done by hand instead of through GoogleAuthorizationCodeTokenRequest so the request can
     * carry PKCE and omit client_secret when the OAuth client has none.
     */
    private fun exchangeAuthorizationCode(code: String): TokenResult {
        val verifier = syncPreferences.googleDriveCodeVerifier().get()
        if (verifier.isBlank()) {
            throw IllegalStateException(context.stringResource(AMR.strings.pref_account_sync_needs_sign_in))
        }

        // ANK: the token request has to name the same client and redirect the browser used.
        val client = oauthClient()
        val body = formBody(
            buildList {
                add("client_id" to client.clientId)
                client.clientSecret?.let { add("client_secret" to it) }
                add("code" to code)
                add("redirect_uri" to client.redirectUri)
                add("grant_type" to "authorization_code")
                add("code_verifier" to verifier)
            },
        )

        val connection = (URL(TOKEN_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            connectTimeout = HTTP_TIMEOUT_MS
            readTimeout = HTTP_TIMEOUT_MS
        }

        return try {
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val success = connection.responseCode in 200..299
            val responseBody = (if (success) connection.inputStream else connection.errorStream)
                ?.use { it.readBytes().decodeToString() }
                .orEmpty()
            val json = runCatching { JSONObject(responseBody) }.getOrNull()

            if (!success) {
                val reason = describeOAuthError(
                    error = json?.optString("error").orEmpty(),
                    description = json?.optString("error_description"),
                ).ifBlank { "Google answered ${connection.responseCode}" }
                throw IllegalStateException(reason)
            }

            val accessToken = json?.optString("access_token").orEmpty()
            if (accessToken.isBlank()) throw IllegalStateException("Google returned no access token")
            TokenResult(accessToken, json?.optString("refresh_token").orEmpty())
        } finally {
            connection.disconnect()
        }
    }

    /** True when this phone holds tokens for a Google account. */
    fun isSignedIn(): Boolean = syncPreferences.googleDriveRefreshToken().get().isNotBlank()

    /** Email of the signed-in Google account, or an empty string when signed out. */
    fun accountEmail(): String = syncPreferences.googleAccountEmail().get()

    /** Forgets the account on this device. Progress already synced stays in Drive. */
    fun signOut() {
        syncPreferences.googleDriveAccessToken().set("")
        syncPreferences.googleDriveRefreshToken().set("")
        syncPreferences.googleAccountEmail().set("")
        syncPreferences.googleAccountName().set("")
        syncPreferences.googleAccountId().set("")
        driveService = null
    }

    /** Reads the account behind an access token, so both apps can share one identity. */
    private fun fetchAccountInfo(accessToken: String): GoogleAccountInfo? {
        val connection = (URL(USERINFO_URL).openConnection() as HttpURLConnection).apply {
            setRequestProperty("Authorization", "Bearer $accessToken")
            connectTimeout = HTTP_TIMEOUT_MS
            readTimeout = HTTP_TIMEOUT_MS
        }
        return try {
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return null
            val body = connection.inputStream.use { it.readBytes().decodeToString() }
            val json = JSONObject(body)
            GoogleAccountInfo(
                email = json.optString("email"),
                name = json.optString("name"),
                id = json.optString("sub"),
            )
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, throwable = e) { "Failed to read the Google account" }
            null
        } finally {
            connection.disconnect()
        }
    }

    data class GoogleAccountInfo(
        val email: String,
        val name: String,
        val id: String,
    )

    /**
     * Launches an Intent to open the user's default browser for Google Drive sign-in.
     * The Intent carries the authorization URL, which prompts the user to sign in
     * and grant the application permission to access their Google Drive account.
     * @return An Intent configured to launch a browser for Google Drive OAuth sign-in.
     */
    fun getSignInIntent(): Intent {
        // ANK: with a Web client configured the reply comes back to a loopback address, which the
        // login activity has to listen for, so it opens the browser itself.
        if (usesLoopbackRedirect()) {
            return Intent(context, GoogleDriveLoginActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(GoogleDriveLoginActivity.EXTRA_LOOPBACK, true)
            }
        }

        val authorizationUrl = generateAuthorizationUrl()

        return Intent(Intent.ACTION_VIEW).apply {
            data = authorizationUrl.toUri()
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    /** The consent URL for the configured client; also used by the loopback sign-in flow. */
    fun signInUrl(): String = generateAuthorizationUrl()

    /**
     * Generates the authorization URL required for the user to grant the application
     * permission to access their Google Drive account.
     * Sets the approval prompt to "force" to ensure that the user is always prompted to grant access,
     * even if they have previously granted access.
     * @return The authorization URL.
     */
    private fun generateAuthorizationUrl(): String {
        val client = oauthClient()

        // ANK: PKCE. The verifier stays on the device until the redirect comes back.
        val verifier = newCodeVerifier()
        syncPreferences.googleDriveCodeVerifier().set(verifier)

        return AUTH_URL + "?" + formBody(
            listOf(
                "client_id" to client.clientId,
                "redirect_uri" to client.redirectUri,
                "response_type" to "code",
                "scope" to AUTH_SCOPES,
                "access_type" to "offline",
                // ANK: select_account matters: without it Google silently reuses the account the
                // browser signed in with last, which is often not the one added as a test user, and
                // then answers 403 access_denied ("has not completed the Google verification
                // process") instead of showing a picker.
                "prompt" to "select_account consent",
                "code_challenge" to codeChallenge(verifier),
                "code_challenge_method" to "S256",
            ),
        )
    }
    internal suspend fun refreshToken() = withIOContext {
        val refreshToken = syncPreferences.googleDriveRefreshToken().get()

        val credential = credentialBuilder().build()

        if (refreshToken == "") {
            throw Exception(context.stringResource(SYMR.strings.google_drive_not_signed_in))
        }

        credential.refreshToken = refreshToken

        try {
            credential.refreshToken()
            val newAccessToken = credential.accessToken
            // Save the new access token
            syncPreferences.googleDriveAccessToken().set(newAccessToken)
            setupGoogleDriveService(newAccessToken, credential.refreshToken)
        } catch (e: TokenResponseException) {
            val error = e.details.error ?: ""
            if (error == "invalid_grant") {
                // The refresh token is invalid, prompt the user to sign in again
                this@GoogleDriveService.logcat(LogPriority.ERROR, throwable = e) {
                    "Refresh token is invalid, prompt user to sign in again"
                }
                throw Exception(describeOAuthError(error, e.message), e)
            } else {
                // Token refresh failed; handle this situation
                this@GoogleDriveService.logcat(LogPriority.ERROR) { "Failed to refresh access token ${e.message}" }
                this@GoogleDriveService.logcat(LogPriority.ERROR) { "Google Drive sync will be disabled" }
                throw Exception(describeOAuthError(error, e.message), e)
            }
        } catch (e: IOException) {
            // Token refresh failed; handle this situation
            this@GoogleDriveService.logcat(LogPriority.ERROR, throwable = e) { "Failed to refresh access token" }
            this@GoogleDriveService.logcat(LogPriority.ERROR) { "Google Drive sync will be disabled" }
            throw e.message?.let { Exception(it, e) } ?: Exception("Unknown error", e)
        }
    }

    /**
     * ANK: a credential builder for the client that issued the tokens. Refreshing a token only
     * works with the same client, so a loopback (Web client) sign-in must refresh with it too.
     */
    private fun credentialBuilder(): GoogleCredential.Builder {
        val client = oauthClient()
        val builder = GoogleCredential.Builder()
            .setJsonFactory(GsonFactory.getDefaultInstance())
            .setTransport(NetHttpTransport())

        return if (client.clientSecret != null) {
            builder.setClientSecrets(client.clientId, client.clientSecret)
        } else {
            val installed = loadClientSecrets().installed
                ?: throw IllegalStateException(context.stringResource(AMR.strings.google_drive_not_configured))
            builder.setClientSecrets(installed.clientId, installed.clientSecret.orEmpty())
        }
    }

    /**
     * Sets up the Google Drive service using the provided access token and refresh token.
     * @param accessToken The access token obtained from the SyncPreferences.
     * @param refreshToken The refresh token obtained from the SyncPreferences.
     */
    private fun setupGoogleDriveService(accessToken: String, refreshToken: String) {
        val jsonFactory: GsonFactory = GsonFactory.getDefaultInstance()

        val credential = credentialBuilder().build()

        credential.accessToken = accessToken
        credential.refreshToken = refreshToken

        driveService = Drive.Builder(
            NetHttpTransport(),
            jsonFactory,
            credential,
        ).setApplicationName(context.stringResource(MR.strings.app_name))
            .build()
    }

    /**
     * Handles the authorization code returned after the user has granted the application permission to access their
     * Google Drive account.
     * It obtains the access token and refresh token using the authorization code, saves the tokens to the
     * SyncPreferences, sets up the Google Drive service using the obtained tokens, and initializes the service.
     * @param authorizationCode The authorization code obtained from the OAuthCallbackServer.
     * @param activity The current activity.
     * @param onSuccess A callback function to be called on successful authorization.
     * @param onFailure A callback function to be called on authorization failure.
     */
    fun handleAuthorizationCode(
        authorizationCode: String,
        activity: Activity,
        onSuccess: () -> Unit,
        onFailure: (String) -> Unit,
    ) {
        // ANK: the token request can throw (missing client config, invalid code, network), so it
        // must be inside the try block to surface a readable error instead of crashing the app.
        try {
            val tokens = exchangeAuthorizationCode(authorizationCode)

            val accessToken = tokens.accessToken
            val refreshToken = tokens.refreshToken

            // Save the tokens to SyncPreferences
            syncPreferences.googleDriveAccessToken().set(accessToken)
            if (refreshToken.isNotBlank()) {
                syncPreferences.googleDriveRefreshToken().set(refreshToken)
            }
            syncPreferences.googleDriveCodeVerifier().set("")

            // ANK: remember which account this is, so phone and desktop can tell they are the same
            // person instead of trusting whatever address was typed in.
            fetchAccountInfo(accessToken)?.let { info ->
                syncPreferences.googleAccountEmail().set(info.email)
                syncPreferences.googleAccountName().set(info.name)
                syncPreferences.googleAccountId().set(info.id)
            }

            setupGoogleDriveService(accessToken, refreshToken)
            initGoogleDriveService()

            activity.runOnUiThread {
                onSuccess()
            }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, throwable = e) { "Failed to handle authorization code" }
            activity.runOnUiThread {
                onFailure(e.localizedMessage ?: "Unknown error")
            }
        }
    }
}
