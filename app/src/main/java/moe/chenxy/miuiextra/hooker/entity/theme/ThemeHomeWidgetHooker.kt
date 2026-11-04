package moe.chenxy.miuiextra.hooker.entity.theme

import android.util.Log
import com.highcapable.yukihookapi.hook.entity.YukiBaseHooker
import com.highcapable.yukihookapi.hook.factory.toClass
import de.robv.android.xposed.XC_MethodReplacement
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XSharedPreferences
import moe.chenxy.miuiextra.BuildConfig

/**
 * 桌面（com.miui.home）付费小组件兼容 Hooker，整合自 WhatIsThis。
 *
 * 1. 关闭 MaMl 付费小组件入口（配合负一屏 / 主题商店侧实现全免费语义）
 * 2. 允许桌面侧 MaMl 小组件自动开始下载
 * 3. [ThemeDrmBypass] 绕过 framework DRM 校验（第三方图标包应用入口）
 *
 * Author: Art_Chen
 * Date: 2026-10-22
 */
object ThemeHomeWidgetHooker : YukiBaseHooker() {

    private const val TAG = "Art_Chen"

    override fun onHook() {
        val mainPrefs =
            XSharedPreferences(BuildConfig.APPLICATION_ID, "chen_main_settings")
        mainPrefs.reload()
        if (!mainPrefs.getBoolean("theme_compatible_enabled", false)) return

        ThemeDrmBypass.install()

        runCatching {
            XposedBridge.hookAllMethods(
                "com.miui.maml.widget.edit.MamlutilKt".toClass(),
                "themeManagerSupportPaidWidget",
                XC_MethodReplacement.returnConstant(false),
            )
        }.onFailure { Log.w(TAG, "[ThemeCompat] home themeManagerSupportPaidWidget failed: $it") }

        runCatching {
            XposedBridge.hookAllMethods(
                "com.miui.home.launcher.gadget.MaMlPendingHostView".toClass(),
                "isCanAutoStartDownload",
                XC_MethodReplacement.returnConstant(true),
            )
        }.onFailure { Log.w(TAG, "[ThemeCompat] home isCanAutoStartDownload failed: $it") }
    }
}
