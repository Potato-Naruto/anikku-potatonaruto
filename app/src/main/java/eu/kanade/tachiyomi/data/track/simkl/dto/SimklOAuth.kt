package eu.kanade.tachiyomi.data.track.simkl.dto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * AUTH V2 grant. Access tokens last 7 days, refresh tokens 180 days and slide forward on every
 * use, so [obtainedAt] must be refreshed alongside the token.
 */
@Serializable
data class SimklOAuth(
    @SerialName("access_token")
    val accessToken: String,
    @SerialName("refresh_token")
    val refreshToken: String? = null,
    @SerialName("expires_in")
    val expiresIn: Long = ACCESS_TOKEN_TTL_SECONDS,
    @SerialName("token_type")
    val tokenType: String = "Bearer",
    val scope: String = "media:read media:write",
    @SerialName("obtained_at")
    val obtainedAt: Long = 0L,
) {
    val expiresAt: Long
        get() = obtainedAt + expiresIn * 1_000L

    /** Refresh a day early rather than waiting for the request to fail. */
    val isExpired: Boolean
        get() = System.currentTimeMillis() >= expiresAt - REFRESH_MARGIN_MS

    val isRefreshExpired: Boolean
        get() = obtainedAt <= 0L || System.currentTimeMillis() >= obtainedAt + REFRESH_TOKEN_TTL_MS

    companion object {
        const val ACCESS_TOKEN_TTL_SECONDS = 604_800L
        private const val REFRESH_MARGIN_MS = 24 * 60 * 60 * 1_000L
        private const val REFRESH_TOKEN_TTL_MS = 180L * 24 * 60 * 60 * 1_000L
    }
}
