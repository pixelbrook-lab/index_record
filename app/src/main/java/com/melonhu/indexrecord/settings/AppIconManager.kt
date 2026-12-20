package com.melonhu.indexrecord.settings

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import com.melonhu.indexrecord.R

internal enum class AppIcon(
    val alias: String,
    @StringRes val label: Int,
    @DrawableRes val icon: Int
) {
    CLASSIC("LauncherClassic", R.string.settings_app_icon_classic, R.mipmap.ic_launcher),
    CHRISTMAS("LauncherChristmas", R.string.settings_app_icon_christmas, R.mipmap.ic_launcher_christmas),
    DRESS("LauncherNt22r", R.string.settings_app_icon_nt22r, R.mipmap.ic_launcher_nt22r),
    PAJAMAS("LauncherPajamas", R.string.settings_app_icon_pajamas, R.mipmap.ic_launcher_pajamas),
    KIMONO("LauncherKimono", R.string.settings_app_icon_kimono, R.mipmap.ic_launcher_kimono),
    CHEERLEADER("LauncherCheerleader", R.string.settings_app_icon_cheerleader, R.mipmap.ic_launcher_cheerleader);

    fun component(context: Context) =
        ComponentName(context.packageName, "com.melonhu.indexrecord.$alias")
}

internal object AppIconManager {
    // PackageManager persists the selection across process restarts.
    fun current(context: Context): AppIcon {
        val pm = context.packageManager
        return AppIcon.entries.firstOrNull {
            pm.getComponentEnabledSetting(it.component(context)) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        } ?: AppIcon.CLASSIC
    }

    // Restore the manifest defaults whenever possible. On older launchers enable the
    // target first, so an interrupted update cannot leave the app without an entry.
    internal fun changes(target: AppIcon, state: (AppIcon) -> Int): List<Pair<AppIcon, Int>> =
        (listOf(target) + (AppIcon.entries - target)).mapNotNull { option ->
            val desired = when {
                target == AppIcon.CLASSIC -> PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                option == target -> PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                option == AppIcon.CLASSIC -> PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                else -> PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
            }
            if (state(option) == desired) null else option to desired
        }

    fun apply(context: Context, target: AppIcon) {
        val pm = context.packageManager
        val changes = changes(target) { pm.getComponentEnabledSetting(it.component(context)) }
        if (changes.isEmpty()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.setComponentEnabledSettings(changes.map { (icon, state) ->
                PackageManager.ComponentEnabledSetting(icon.component(context), state, PackageManager.DONT_KILL_APP)
            })
        } else {
            for ((icon, state) in changes) {
                pm.setComponentEnabledSetting(icon.component(context), state, PackageManager.DONT_KILL_APP)
            }
        }
    }
}
