package eu.kanade.tachiyomi.ui.setting.track

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import eu.kanade.tachiyomi.data.sync.service.GoogleDriveService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import logcat.LogPriority
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.ank.AMR
import tachiyomi.i18n.sy.SYMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

class GoogleDriveLoginActivity : BaseOAuthLoginActivity() {
    private val googleDriveService = Injekt.get<GoogleDriveService>()

    /** True while the browser is open and the loopback address is being listened on. */
    private var waitingForBrowser = false

    /** True once the outcome is decided, so a late callback cannot overwrite it. */
    private var settled = false

    private var resumeCheck: Job? = null

    /** True once the browser actually covered this activity; before that onResume means nothing. */
    private var browserTookFocus = false

    override fun onPause() {
        super.onPause()
        if (waitingForBrowser && !settled) {
            browserTookFocus = true
        }
    }

    /**
     * ANK: Google can refuse the sign-in without ever calling back (an unverified OAuth app shows
     * "Access blocked" inside the browser). When the user comes back to the app with no code, say
     * so right away instead of leaving them on a loading screen until the wait times out.
     */
    override fun onResume() {
        super.onResume()
        if (!waitingForBrowser || settled || !browserTookFocus) return

        resumeCheck?.cancel()
        resumeCheck = lifecycleScope.launch {
            delay(RESUME_GRACE_MS)
            if (settled || isFinishing || isDestroyed) return@launch
            settled = true
            googleDriveService.cancelLoopbackWait()
            fail(stringResource(AMR.strings.google_drive_login_blocked))
        }
    }

    override fun onDestroy() {
        resumeCheck?.cancel()
        googleDriveService.cancelLoopbackWait()
        super.onDestroy()
    }

    override fun handleResult(uri: Uri) {
        settled = true
        val code = uri.getQueryParameter("code")
        val error = uri.getQueryParameter("error")
        if (code != null) {
            lifecycleScope.launchIO {
                googleDriveService.handleAuthorizationCode(
                    code,
                    this@GoogleDriveLoginActivity,
                    onSuccess = {
                        Toast.makeText(
                            this@GoogleDriveLoginActivity,
                            stringResource(SYMR.strings.google_drive_login_success),
                            Toast.LENGTH_LONG,
                        ).show()

                        returnToSettings()
                    },
                    onFailure = { error ->
                        Toast.makeText(
                            this@GoogleDriveLoginActivity,
                            stringResource(SYMR.strings.google_drive_login_failed, error),
                            Toast.LENGTH_LONG,
                        ).show()
                        returnToSettings()
                    },
                )
            }
        } else if (error != null) {
            Toast.makeText(
                this@GoogleDriveLoginActivity,
                stringResource(
                    SYMR.strings.google_drive_login_failed,
                    googleDriveService.describeOAuthError(error, null),
                ),
                Toast.LENGTH_LONG,
            ).show()

            returnToSettings()
        } else {
            returnToSettings()
        }
    }

    /**
     * ANK: loopback sign-in.
     *
     * Google answers a Web OAuth client on http://127.0.0.1:8130/oauth2redirect instead of a
     * custom scheme, so this activity listens on that address, opens the browser, and feeds the
     * query string it receives into [handleResult] exactly like a custom-scheme redirect.
     */
    override fun onMissingRedirect() {
        if (!intent.getBooleanExtra(EXTRA_LOOPBACK, false)) {
            returnToSettings()
            return
        }

        lifecycleScope.launch {
            val authorizationUrl = try {
                googleDriveService.signInUrl()
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, throwable = e) { "Failed to build the Google sign-in URL" }
                fail(e.localizedMessage ?: stringResource(AMR.strings.google_drive_not_configured))
                return@launch
            }

            try {
                waitingForBrowser = true
                startActivity(Intent(Intent.ACTION_VIEW, authorizationUrl.toUri()))
            } catch (e: ActivityNotFoundException) {
                logcat(LogPriority.ERROR, throwable = e) { "No browser for Google sign-in" }
                fail(e.localizedMessage ?: stringResource(AMR.strings.google_drive_not_configured))
                return@launch
            }

            val result = withContext(Dispatchers.IO) {
                runCatching { googleDriveService.awaitLoopbackRedirect() }
            }
            if (settled || isFinishing || isDestroyed) return@launch

            val query = result.getOrNull()
            if (query.isNullOrBlank()) {
                settled = true
                val reason = result.exceptionOrNull()?.localizedMessage
                    ?: stringResource(AMR.strings.google_drive_login_timed_out)
                fail(reason)
                return@launch
            }

            handleResult(Uri.parse("anikku-loopback://oauth2redirect?$query"))
        }
    }

    private fun fail(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        returnToSettings()
    }

    companion object {
        /** Marks an intent that should sign in through the loopback address. */
        const val EXTRA_LOOPBACK = "eu.kanade.tachiyomi.EXTRA_LOOPBACK"

        /** How long to keep waiting for the redirect after the browser comes back to the app. */
        private const val RESUME_GRACE_MS = 2_500L
    }
}
