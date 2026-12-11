package eu.kanade.domain.ui.model

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager

enum class AppIcon(val aliasName: String) {
    DEFAULT("eu.kanade.tachiyomi.ui.main.MainActivityDefault"),
    ANIKUN1("eu.kanade.tachiyomi.ui.main.MainActivityAnikun1"),
    ANIKUN2("eu.kanade.tachiyomi.ui.main.MainActivityAnikun2"),
    ANIKUN3("eu.kanade.tachiyomi.ui.main.MainActivityAnikun3"),
    ONIGIRI1("eu.kanade.tachiyomi.ui.main.MainActivityOnigiri1"),
    ONIGIRI2("eu.kanade.tachiyomi.ui.main.MainActivityOnigiri2"),
    MANGEKYOU("eu.kanade.tachiyomi.ui.main.MainActivityMangekyou"),
    PIKACHU("eu.kanade.tachiyomi.ui.main.MainActivityPikachu"),
    CINNAMOROLL("eu.kanade.tachiyomi.ui.main.MainActivityCinnamoroll"),
}

fun setAppIcon(context: Context, appIcon: AppIcon) {
    val pm = context.packageManager
    val packageName = context.packageName

    // List of all activity aliases
    val allAliases = AppIcon.entries.map { it.aliasName }

    // Enable the selected alias and disable all others
    for (alias in allAliases) {
        val component = ComponentName(packageName, alias)
        val newState = if (alias == appIcon.aliasName) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }

        pm.setComponentEnabledSetting(
            component,
            newState,
            PackageManager.DONT_KILL_APP,
        )
    }
}

/**
 * Re-applies the persisted launcher icon on startup.
 *
 * Icons removed from [AppIcon] are also removed from the manifest, so a user who had one of them
 * selected would be left with every launcher alias disabled and the app would vanish from their
 * launcher. The enum preference already falls back to [AppIcon.DEFAULT] for unknown values, so
 * this only has to make sure the fallback alias is actually enabled.
 */
fun ensureAppIconApplied(context: Context, appIcon: AppIcon) {
    val pm = context.packageManager
    val component = ComponentName(context.packageName, appIcon.aliasName)
    val state = pm.getComponentEnabledSetting(component)
    if (state != PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
        setAppIcon(context, appIcon)
    }
}

/**
 * Gets the currently enabled launcher icon alias from the package manager.
 * Used to automatically apply icon fill color on the loading screen.
 */
fun Context.getCurrentLauncherIconAlias(): String? {
    val pm = packageManager
    val packageName = packageName

    // Iterate through all AppIcon aliases and find the enabled one
    return AppIcon.entries.mapNotNull { alias ->
        val component = ComponentName(packageName, alias.aliasName)
        val state = pm.getComponentEnabledSetting(component)
        if (state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
            alias.aliasName
        } else {
            null
        }
    }.firstOrNull() ?: AppIcon.DEFAULT.aliasName
}
