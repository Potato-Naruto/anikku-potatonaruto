package app.anikku.desktop.data

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.awt.Desktop
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class GoogleAuthException(message: String) : Exception(message)

@Serializable
private data class ClientSecretsFile(
    val installed: ClientSecrets = ClientSecrets(),
    val web: ClientSecrets = ClientSecrets(),
) {
    @Serializable
    data class ClientSecrets(
        @SerialName("client_id") val clientId: String = "",
        @SerialName("client_secret") val clientSecret: String = "",
    )
}

@Serializable
private data class TokenResponse(
    @SerialName("access_token") val accessToken: String = "",
    @SerialName("refresh_token") val refreshToken: String = "",
    @SerialName("expires_in") val expiresIn: Long = 0L,
    val error: String = "",
    @SerialName("error_description") val errorDescription: String = "",
)

@Serializable
private data class UserInfo(
    val email: String = "",
    val name: String = "",
    val sub: String = "",
)

/**
 * Sign-in with the Google account, from the desktop app.
 *
 * Uses the system browser and a short-lived loopback listener, which is how installed apps are
 * meant to obtain an authorization code: no embedded web view and no password ever reaches this
 * program. PKCE protects the exchange because the desktop client is not a confidential client.
 */
object GoogleAuth {
    private const val AUTH_URL = "https://accounts.google.com/o/oauth2/v2/auth"
    private const val TOKEN_URL = "https://oauth2.googleapis.com/token"
    private const val USERINFO_URL = "https://openidconnect.googleapis.com/v1/userinfo"

    /**
     * Google only accepts a redirect URI that the OAuth client has registered, so the listener uses
     * the same fixed address the Android build does instead of a random port. A "Desktop app"
     * client accepts any loopback port, so the fixed one works for that client type as well.
     */
    private const val LOOPBACK_PORT = 8130
    private const val REDIRECT_PATH = "/oauth2redirect"
    private const val SCOPE = "openid email profile https://www.googleapis.com/auth/drive.appdata"
    private const val REFRESH_MARGIN_MS = 60_000L

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val http: HttpClient by lazy {
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .build()
    }

    private data class OAuthClient(val clientId: String, val clientSecret: String)

    private fun clientSecrets(): OAuthClient {
        val file = GoogleAccountStore.defaultClientSecretsFile()
        if (!Files.exists(file)) {
            throw GoogleAuthException(
                "Google sign-in needs an OAuth client. Paste its client ID and secret in " +
                    "Settings → Google account, or save the downloaded JSON as $file",
            )
        }
        val secrets = runCatching {
            json.decodeFromString<ClientSecretsFile>(Files.readString(file))
        }.getOrElse { throw GoogleAuthException("Could not read $file: ${it.message}") }

        // A "web" client wins when both are present: Google requires such a client to use its
        // registered redirect URI, which is the loopback address below. The "installed" block is
        // the fallback for older files that only carry one client.
        val client = listOf(secrets.web, secrets.installed).firstOrNull { it.clientId.isNotBlank() }
            ?: throw GoogleAuthException("client_secrets.json has no client_id")

        // Confidential (web) clients need the secret; Android clients ship without one and rely on
        // PKCE alone, so a blank secret is sent as no client_secret at all.
        return OAuthClient(client.clientId, client.clientSecret)
    }

    /** Opens the browser, waits for the redirect and returns the signed-in account. */
    fun signIn(): GoogleAccount {
        if (!Desktop.isDesktopSupported()) {
            throw GoogleAuthException("This system cannot open a browser for Google sign-in")
        }
        val secrets = clientSecrets()
        val verifier = randomToken()
        val state = randomToken()
        val result = CompletableFuture<String>()

        val server = try {
            HttpServer.create(InetSocketAddress("127.0.0.1", LOOPBACK_PORT), 0)
        } catch (e: java.net.BindException) {
            throw GoogleAuthException(
                "Port $LOOPBACK_PORT is already in use. Close the other Anikku sign-in window and try again.",
            )
        }
        server.createContext(REDIRECT_PATH) { exchange ->
            val params = parseQuery(exchange.requestURI.rawQuery.orEmpty())
            val error = params["error"]
            val code = params["code"]
            val body = when {
                error != null -> "Anikku could not sign in: $error. You can close this tab."
                code != null -> "Anikku is connected. You can close this tab."
                else -> "Waiting for Google…"
            }
            val bytes = "<html><body><h3>$body</h3></body></html>".toByteArray()
            exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }

            when {
                error != null -> result.complete("error:${params["error_description"] ?: error}")
                code != null -> result.complete(code)
            }
        }
        server.start()

        try {
            val redirectUri = "http://127.0.0.1:$LOOPBACK_PORT$REDIRECT_PATH"
            val authorizationUrl = buildString {
                append(AUTH_URL)
                append("?client_id=").append(encode(secrets.clientId))
                append("&redirect_uri=").append(encode(redirectUri))
                append("&response_type=code")
                append("&scope=").append(encode(SCOPE))
                append("&access_type=offline")
                // The account picker is not optional: Google otherwise reuses whichever Google
                // account the browser used last, and an account that is not a test user of the
                // OAuth consent screen gets 403 access_denied without ever seeing a chooser.
                append("&prompt=").append(encode("select_account consent"))
                append("&state=").append(state)
                append("&code_challenge=").append(codeChallenge(verifier))
                append("&code_challenge_method=S256")
            }
            Desktop.getDesktop().browse(URI(authorizationUrl))

            val answer = result.get(5, TimeUnit.MINUTES)
            if (answer.startsWith("error:")) {
                throw GoogleAuthException(describe(answer.removePrefix("error:")))
            }

            val token = exchangeCode(secrets, answer, redirectUri, verifier)
            val info = userInfo(token.accessToken)
            return GoogleAccount(
                refreshToken = token.refreshToken,
                accessToken = token.accessToken,
                expiresAt = System.currentTimeMillis() + token.expiresIn * 1_000L,
                email = info.email,
                name = info.name,
                accountId = info.sub,
            )
        } finally {
            server.stop(0)
        }
    }

    /** Returns an account with a usable access token, refreshing it when it is about to expire. */
    fun refresh(account: GoogleAccount): GoogleAccount {
        if (!account.signedIn) throw GoogleAuthException("Not signed in with Google")
        if (account.accessToken.isNotBlank() && account.expiresAt > System.currentTimeMillis() + REFRESH_MARGIN_MS) {
            return account
        }

        val secrets = clientSecrets()
        val token = postToken(
            form(
                buildMap {
                    put("client_id", secrets.clientId)
                    secrets.clientSecret.takeIf(String::isNotBlank)?.let { put("client_secret", it) }
                    put("refresh_token", account.refreshToken)
                    put("grant_type", "refresh_token")
                },
            ),
        )
        return account.copy(
            accessToken = token.accessToken,
            expiresAt = System.currentTimeMillis() + token.expiresIn * 1_000L,
        )
    }

    private fun exchangeCode(
        secrets: OAuthClient,
        code: String,
        redirectUri: String,
        verifier: String,
    ): TokenResponse = postToken(
        form(
            buildMap {
                put("client_id", secrets.clientId)
                secrets.clientSecret.takeIf(String::isNotBlank)?.let { put("client_secret", it) }
                put("code", code)
                put("redirect_uri", redirectUri)
                put("grant_type", "authorization_code")
                put("code_verifier", verifier)
            },
        ),
    )

    private fun postToken(body: String): TokenResponse {
        val request = HttpRequest.newBuilder(URI(TOKEN_URL))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        val token = runCatching { json.decodeFromString<TokenResponse>(response.body()) }.getOrNull()
            ?: throw GoogleAuthException("Google answered ${response.statusCode()}")

        if (token.error.isNotBlank()) {
            throw GoogleAuthException(token.errorDescription.ifBlank { token.error })
        }
        if (token.accessToken.isBlank()) {
            throw GoogleAuthException("Google returned no access token")
        }
        return token
    }

    private fun userInfo(accessToken: String): UserInfo {
        val request = HttpRequest.newBuilder(URI(USERINFO_URL))
            .header("Authorization", "Bearer $accessToken")
            .GET()
            .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        if (response.statusCode() != 200) {
            throw GoogleAuthException("Could not read the Google account (${response.statusCode()})")
        }
        return json.decodeFromString<UserInfo>(response.body())
    }

    /**
     * Turns Google's short error into something the Settings screen can act on.
     *
     * `access_denied` is the one users hit: it means the OAuth consent screen does not allow this
     * account — either the app is still in Testing and the account is not a test user, or the app
     * was published without verification and its Drive scope needs it.
     */
    private fun describe(error: String): String = when {
        // A deleted OAuth client rejects every account, so say that instead of echoing the code.
        error.contains("deleted_client", ignoreCase = true) ||
            error.contains("has been deleted", ignoreCase = true) ->
            "Google deleted the OAuth client this build signs in with (deleted_client). Create a new " +
                "OAuth client of type Web application in Google Cloud Console, register " +
                "http://127.0.0.1:8130/oauth2redirect as a redirect URI, and put its client ID and " +
                "secret into the build."

        error.contains("access_denied", ignoreCase = true) ||
            error.contains("has not completed", ignoreCase = true) ->
            "Google refused this account (access_denied). In Google Cloud Console → APIs & Services → " +
                "OAuth consent screen: either add this exact account under Audience → Test users, or " +
                "keep the app in Testing while it is unverified. Then sign in again and pick that " +
                "account in the chooser."

        else -> error
    }

    private fun form(values: Map<String, String>): String = values.entries
        .joinToString("&") { (key, value) -> "${encode(key)}=${encode(value)}" }

    private fun encode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8)

    private fun parseQuery(query: String): Map<String, String> = query
        .split("&")
        .mapNotNull { part ->
            val index = part.indexOf('=')
            if (index <= 0) return@mapNotNull null
            val key = java.net.URLDecoder.decode(part.substring(0, index), StandardCharsets.UTF_8)
            val value = java.net.URLDecoder.decode(part.substring(index + 1), StandardCharsets.UTF_8)
            key to value
        }
        .toMap()

    private fun randomToken(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun codeChallenge(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray())
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }
}
