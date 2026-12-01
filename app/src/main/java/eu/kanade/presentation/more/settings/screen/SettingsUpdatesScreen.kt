package eu.kanade.presentation.more.settings.screen

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.core.content.ContextCompat
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.presentation.more.settings.Preference
import eu.kanade.presentation.more.settings.screen.about.AboutScreen
import eu.kanade.tachiyomi.data.updater.AppUpdateChecker
import eu.kanade.tachiyomi.data.updater.AppUpdateJob
import eu.kanade.tachiyomi.data.updater.RELEASE_URL
import eu.kanade.tachiyomi.ui.more.NewUpdateScreen
import eu.kanade.tachiyomi.util.system.toast
import exh.source.ExhPreferences
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.coroutines.launch
import tachiyomi.domain.release.interactor.GetApplicationRelease
import tachiyomi.i18n.MR
import tachiyomi.i18n.ank.AMR
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * Dedicated settings menu for app updates: manual check, auto-update mode and pre-releases.
 */
object SettingsUpdatesScreen : SearchableSettings {
    @Suppress("unused")
    private fun readResolve(): Any = SettingsUpdatesScreen

    @ReadOnlyComposable
    @Composable
    override fun getTitleRes() = AMR.strings.pref_category_updates

    @Composable
    override fun getPreferences(): List<Preference> {
        val context = LocalContext.current
        val navigator = LocalNavigator.currentOrThrow
        val uriHandler = LocalUriHandler.current
        val scope = rememberCoroutineScope()

        val exhPreferences = remember { Injekt.get<ExhPreferences>() }
        val includePrereleases by exhPreferences.appIncludePrereleases().collectAsState()
        var isChecking by remember { mutableStateOf(false) }

        return listOf(
            Preference.PreferenceGroup(
                title = stringResource(AMR.strings.pref_updates_group_title),
                preferenceItems = persistentListOf(
                    Preference.PreferenceItem.TextPreference(
                        title = stringResource(AMR.strings.pref_check_updates_now),
                        subtitle = if (isChecking) {
                            stringResource(AMR.strings.pref_checking_for_updates)
                        } else {
                            null
                        },
                        enabled = !isChecking,
                        onClick = {
                            scope.launch {
                                isChecking = true
                                try {
                                    val checker = AppUpdateChecker(peekIntoPreview = includePrereleases)
                                    when (
                                        val result = checker.checkForUpdate(
                                            context = context,
                                            forceCheck = true,
                                        )
                                    ) {
                                        is GetApplicationRelease.Result.NewUpdate -> {
                                            navigator.push(
                                                NewUpdateScreen(
                                                    versionName = result.release.version,
                                                    changelogInfo = result.release.info,
                                                    releaseLink = result.release.releaseLink,
                                                    downloadLink = result.release.downloadLink,
                                                ),
                                            )
                                        }
                                        is GetApplicationRelease.Result.NoNewUpdate -> {
                                            context.toast(MR.strings.update_check_no_new_updates)
                                        }
                                        is GetApplicationRelease.Result.OsTooOld -> {
                                            context.toast(MR.strings.update_check_eol)
                                        }
                                    }
                                } catch (e: Exception) {
                                    context.toast(e.message)
                                } finally {
                                    isChecking = false
                                }
                            }
                        },
                    ),
                    Preference.PreferenceItem.ListPreference(
                        preference = exhPreferences.appAutoUpdateMode(),
                        entries = persistentMapOf(
                            ExhPreferences.AUTO_UPDATE_OFF to stringResource(AMR.strings.pref_auto_update_off),
                            ExhPreferences.AUTO_UPDATE_WIFI to stringResource(AMR.strings.pref_auto_update_wifi),
                            ExhPreferences.AUTO_UPDATE_ALWAYS to stringResource(AMR.strings.pref_auto_update_always),
                        ),
                        title = stringResource(AMR.strings.pref_auto_update_title),
                        subtitle = stringResource(AMR.strings.pref_auto_update_summary),
                        onValueChanged = {
                            // Re-schedule (or cancel) the periodic check with the new constraints.
                            ContextCompat.getMainExecutor(context).execute { AppUpdateJob.setupTask(context) }
                            true
                        },
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = exhPreferences.appIncludePrereleases(),
                        title = stringResource(AMR.strings.pref_include_prereleases),
                        subtitle = stringResource(AMR.strings.pref_include_prereleases_summary),
                    ),
                ),
            ),
            Preference.PreferenceGroup(
                title = stringResource(AMR.strings.pref_updates_status_title),
                preferenceItems = persistentListOf(
                    Preference.PreferenceItem.TextPreference(
                        title = stringResource(AMR.strings.pref_current_version),
                        subtitle = AboutScreen.getVersionName(withBuildDate = true),
                    ),
                    Preference.PreferenceItem.TextPreference(
                        title = stringResource(AMR.strings.pref_open_releases_page),
                        subtitle = RELEASE_URL,
                        onClick = { uriHandler.openUri(RELEASE_URL) },
                    ),
                ),
            ),
        )
    }
}
