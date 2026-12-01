package eu.kanade.tachiyomi.data.track.simkl

import eu.kanade.tachiyomi.BuildConfig
import eu.kanade.tachiyomi.data.track.simkl.SimklApi.Companion.CLIENT_ID
import okhttp3.Interceptor
import okhttp3.Response
import uy.kohesive.injekt.injectLazy

class SimklInterceptor : Interceptor {

    private val tokenStore: SimklTokenStore by injectLazy()

    override fun intercept(chain: Interceptor.Chain): Response {
        val oauth = tokenStore.load() ?: throw Exception("Not authenticated with Simkl")

        // `app-name`/`app-version` are required by Simkl's API rules for every authenticated call.
        val authRequest = chain.request().newBuilder()
            .addHeader("Authorization", "Bearer ${oauth.accessToken}")
            .addHeader("simkl-api-key", CLIENT_ID)
            .addHeader("app-name", BuildConfig.APPLICATION_ID)
            .addHeader("app-version", BuildConfig.VERSION_NAME)
            .header("User-Agent", "Anikku v${BuildConfig.VERSION_NAME} (${BuildConfig.APPLICATION_ID})")
            .build()

        return chain.proceed(authRequest)
    }
}
