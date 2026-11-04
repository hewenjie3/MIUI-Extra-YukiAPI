package moe.chenxy.miuiextra.hooker.entity.theme

import android.util.Log
import com.highcapable.yukihookapi.hook.entity.YukiBaseHooker
import com.highcapable.yukihookapi.hook.factory.toClass
import de.robv.android.xposed.XC_MethodReplacement
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XSharedPreferences
import moe.chenxy.miuiextra.BuildConfig

/**
 * 负一屏（com.miui.personalassistant）付费小组件兼容 Hooker，整合自 WhatIsThis。
 *
 * 主题已全免费，本类将付费小组件（MaMl）全部视为免费可下载，
 * 使第三方主题下的小组件不再弹出「主题商店付费组件」拦截。
 * 全部 hook 按「类名 + 方法名」匹配并 runCatching 隔离，版本变化时自动跳过。
 *
 * Author: Art_Chen
 * Date: 2026-10-22
 */
object PersonalAssistantThemeHooker : YukiBaseHooker() {

    private const val TAG = "Art_Chen"
    private val mainPrefs = XSharedPreferences(BuildConfig.APPLICATION_ID, "chen_main_settings")

    override fun onHook() {
        mainPrefs.reload()
        if (!mainPrefs.getBoolean("theme_compatible_enabled", false)) return

        ThemeDrmBypass.install()

        val viewModels = "com.miui.personalassistant.picker.business.detail.PickerDetailViewModel"
        val responses = "com.miui.personalassistant.picker.business.detail.bean.PickerDetailResponse"
        val responseWrappers =
            "com.miui.personalassistant.picker.business.detail.bean.PickerDetailResponseWrapper"

        replaceBool(
            "com.miui.maml.widget.edit.MamlutilKt",
            "themeManagerSupportPaidWidget", false,
        )
        replaceBool(viewModels, "isCanDirectAddMaMl", true)
        replaceBool(
            "com.miui.personalassistant.picker.business.detail.utils.PickerDetailDownloadManager\$Companion",
            "isCanDownload", true,
        )
        replaceBool(
            "com.miui.personalassistant.picker.business.detail.utils.PickerDetailUtil",
            "isCanAutoDownloadMaMl", true,
        )
        replaceBool(responses, "isPay", false)
        replaceBool(responses, "isBought", true)
        replaceBool(responseWrappers, "isPay", false)
        replaceBool(responseWrappers, "isBought", true)
        replaceBool(viewModels, "shouldCheckMamlBoughtState", false)
        replaceBool(viewModels, "isTargetPositionMamlPayAndDownloading", false)
        replaceBool(viewModels, "checkIsIndependentProcessWidgetForPosition", true)
    }

    /**
     * 将指定类的指定方法返回值替换为常量布尔值（WhatIsThis 同款语义）。
     *
     * @param className 目标类全名
     * @param methodName 目标方法名（匹配全部重载）
     * @param value 强制返回的布尔值
     */
    private fun replaceBool(className: String, methodName: String, value: Boolean) {
        runCatching {
            XposedBridge.hookAllMethods(
                className.toClass(), methodName, XC_MethodReplacement.returnConstant(value)
            )
        }.onFailure { Log.w(TAG, "[ThemeCompat] $className#$methodName hook failed: $it") }
    }
}
