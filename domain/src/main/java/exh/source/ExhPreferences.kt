package exh.source

import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.release.service.AppUpdatePolicy

class ExhPreferences(
    private val preferenceStore: PreferenceStore,
) {
    // KMK -->
    fun appShouldAutoUpdate() = preferenceStore.getStringSet(
        "should_auto_update",
        setOf(
            AppUpdatePolicy.DEVICE_ONLY_ON_WIFI,
        ),
    )

    /**
     * Single source of truth for auto-update behaviour.
     * Values: [AUTO_UPDATE_OFF], [AUTO_UPDATE_WIFI] (default), [AUTO_UPDATE_ALWAYS].
     */
    fun appAutoUpdateMode() = preferenceStore.getString("app_auto_update_mode", AUTO_UPDATE_WIFI)

    fun appIncludePrereleases() = preferenceStore.getBoolean("app_include_prereleases", false)

    /** Maps the selected mode onto the legacy [AppUpdatePolicy] restriction set. */
    fun autoUpdateRestrictions(): Set<String> = when (appAutoUpdateMode().get()) {
        AUTO_UPDATE_OFF -> setOf(AppUpdatePolicy.DISABLE_AUTO_DOWNLOAD)
        AUTO_UPDATE_ALWAYS -> emptySet()
        else -> setOf(AppUpdatePolicy.DEVICE_ONLY_ON_WIFI)
    }

    companion object {
        const val AUTO_UPDATE_OFF = "off"
        const val AUTO_UPDATE_WIFI = "wifi"
        const val AUTO_UPDATE_ALWAYS = "always"
    }
    // KMK <--

    // SY -->

    fun logLevel() = preferenceStore.getInt("eh_log_level", 0)
}
