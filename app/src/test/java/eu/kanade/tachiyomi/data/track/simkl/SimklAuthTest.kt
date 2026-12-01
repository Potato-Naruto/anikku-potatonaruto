package eu.kanade.tachiyomi.data.track.simkl

import eu.kanade.tachiyomi.data.track.simkl.dto.SimklOAuth
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SimklAuthTest {

    @Test
    fun `pkce challenge matches the RFC 7636 vector`() {
        val verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"

        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", SimklPkce.challenge(verifier))
    }

    @Test
    fun `pkce verifier is a 43 character url safe value`() {
        val verifier = SimklPkce.verifier()

        assertEquals(43, verifier.length)
        assertTrue(verifier.all { it.isLetterOrDigit() || it == '-' || it == '_' })
    }

    @Test
    fun `access token is refreshed a day before it expires`() {
        val now = System.currentTimeMillis()

        val fresh = SimklOAuth(accessToken = "simkl_at_x", obtainedAt = now)
        assertFalse(fresh.isExpired)

        val nearlyExpired = SimklOAuth(accessToken = "simkl_at_x", obtainedAt = now - 7 * 24 * 60 * 60 * 1_000L)
        assertTrue(nearlyExpired.isExpired)
    }

    @Test
    fun `a grant without an issue time is treated as unusable`() {
        assertTrue(SimklOAuth(accessToken = "simkl_at_x").isRefreshExpired)
    }

    @Test
    fun `refresh token stays valid for 180 days`() {
        val now = System.currentTimeMillis()

        val recent = SimklOAuth(accessToken = "simkl_at_x", obtainedAt = now - 100L * 24 * 60 * 60 * 1_000L)
        assertFalse(recent.isRefreshExpired)

        val stale = SimklOAuth(accessToken = "simkl_at_x", obtainedAt = now - 181L * 24 * 60 * 60 * 1_000L)
        assertTrue(stale.isRefreshExpired)
    }
}
