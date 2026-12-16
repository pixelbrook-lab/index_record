package com.melonhu.indexrecord.settings

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import com.melonhu.indexrecord.R

enum class AppIconOption(
    val storageKey: String,
    val aliasClassName: String,
    @StringRes val labelRes: Int,
    @DrawableRes val previewDrawableRes: Int,
    val isManifestDefault: Boolean = false
) {
    CHRISTMAS_SPHYNX(
        storageKey = "christmas_sphynx",
        aliasClassName = "com.melonhu.indexrecord.LauncherDefault",
        labelRes = R.string.settings_app_icon_christmas_sphynx,
        previewDrawableRes = R.drawable.ic_icon_preview_christmas_sphynx,
        isManifestDefault = true
    ),
    CLASSIC(
        storageKey = "classic",
        aliasClassName = "com.melonhu.indexrecord.LauncherClassic",
        labelRes = R.string.settings_app_icon_classic,
        previewDrawableRes = R.drawable.ic_icon_preview_classic
    ),
    NT22R_DRESS(
        storageKey = "nt22r_dress",
        aliasClassName = "com.melonhu.indexrecord.LauncherNt22r",
        labelRes = R.string.settings_app_icon_nt22r_dress,
        previewDrawableRes = R.drawable.ic_icon_preview_nt22r
    ),
    KOMOE_PAJAMAS(
        storageKey = "komoe_pajamas",
        aliasClassName = "com.melonhu.indexrecord.LauncherPajamas",
        labelRes = R.string.settings_app_icon_komoe_pajamas,
        previewDrawableRes = R.drawable.ic_icon_preview_pajamas
    ),
    NEW_YEAR_KIMONO(
        storageKey = "new_year_kimono",
        aliasClassName = "com.melonhu.indexrecord.LauncherKimono",
        labelRes = R.string.settings_app_icon_new_year_kimono,
        previewDrawableRes = R.drawable.ic_icon_preview_kimono
    ),
    OT09_CHEERLEADER(
        storageKey = "ot09_cheerleader",
        aliasClassName = "com.melonhu.indexrecord.LauncherCheerleader",
        labelRes = R.string.settings_app_icon_ot09_cheerleader,
        previewDrawableRes = R.drawable.ic_icon_preview_cheerleader
    );

    companion object {
        val DEFAULT: AppIconOption = CHRISTMAS_SPHYNX
    }
}

internal data class AliasTransition(
    val option: AppIconOption,
    val enable: Boolean
)

object AppIconManager {

    /**
     * 先启用目标别名，再禁用其他别名，确保系统桌面始终至少存在一个有效的 LAUNCHER 入口。
     */
    internal fun planTransitions(target: AppIconOption): List<AliasTransition> {
        val result = ArrayList<AliasTransition>(AppIconOption.entries.size)
        result.add(AliasTransition(target, enable = true))
        for (option in AppIconOption.entries) {
            if (option != target) {
                result.add(AliasTransition(option, enable = false))
            }
        }
        return result
    }

    internal fun resolveActiveOption(stateOf: (AppIconOption) -> Int): AppIconOption {
        for (option in AppIconOption.entries) {
            if (stateOf(option) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
                return option
            }
        }
        for (option in AppIconOption.entries) {
            if (option.isManifestDefault && stateOf(option) == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT) {
                return option
            }
        }
        return AppIconOption.DEFAULT
    }

    fun currentIcon(context: Context): AppIconOption {
        val pm = context.packageManager
        val pkg = context.packageName
        return resolveActiveOption { option ->
            pm.getComponentEnabledSetting(ComponentName(pkg, option.aliasClassName))
        }
    }

    /**
     * 切换桌面图标；若当前已为目标图标且各别名状态一致则直接返回 false，避免触发无意义的桌面刷新。
     */
    fun applyIcon(context: Context, target: AppIconOption): Boolean {
        val pm = context.packageManager
        val pkg = context.packageName

        val transitions = planTransitions(target)
        var changed = false
        for (step in transitions) {
            val component = ComponentName(pkg, step.option.aliasClassName)
            val currentState = pm.getComponentEnabledSetting(component)
            val desiredState = if (step.enable) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }
            val alreadyEffective = if (step.enable) {
                currentState == PackageManager.COMPONENT_ENABLED_STATE_ENABLED ||
                    (step.option.isManifestDefault && currentState == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
            } else {
                currentState == PackageManager.COMPONENT_ENABLED_STATE_DISABLED ||
                    (!step.option.isManifestDefault && currentState == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
            }
            if (!alreadyEffective) {
                pm.setComponentEnabledSetting(component, desiredState, PackageManager.DONT_KILL_APP)
                changed = true
            }
        }
        return changed
    }
}
