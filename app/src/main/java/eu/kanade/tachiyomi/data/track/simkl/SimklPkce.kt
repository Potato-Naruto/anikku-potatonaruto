package eu.kanade.tachiyomi.data.track.simkl

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * RFC 7636 PKCE helpers. Simkl AUTH V2 mandates `S256`; `plain` is not accepted.
 */
object SimklPkce {

    private val random = SecureRandom()
    private val encoder: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()

    /** 32 random bytes encode to a 43 character verifier, inside the 43..128 range. */
    fun verifier(): String = encoder.encodeToString(ByteArray(32).also(random::nextBytes))

    fun challenge(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(verifier.toByteArray(Charsets.US_ASCII))
        return encoder.encodeToString(digest)
    }

    fun state(): String = verifier()
}
