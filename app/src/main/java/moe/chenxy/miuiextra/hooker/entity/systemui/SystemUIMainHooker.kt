package moe.chenxy.miuiextra.hooker.entity.systemui

import android.util.Log
import moe.chenxy.miuiextra.xposed.XposedRuntime

object SystemUIMainHooker {
    fun onHook() {
        val mainPrefs = XposedRuntime.remotePreferences("chen_main_settings")
        MiBlurCompatUtils.classLoader = XposedRuntime.loader()

        // 音量条动效：音量面板位于 SystemUI 插件(miui.systemui.plugin)内，需经插件 ClassLoader 加载
        SystemUIPluginHook.onHook()

        // 手势条动画
        val homeHandleAnim = mainPrefs?.getBoolean("chen_home_handle_anim", false) ?: false
        Log.w("Art_Chen", "[MainHooker] chen_home_handle_anim=$homeHandleAnim")
        if (homeHandleAnim) {
            runCatching { HomeHandleAnimatorHooker.onHook() }
                .onFailure { Log.w("Art_Chen", "[MainHooker] load HomeHandleAnimatorHooker failed", it) }
        }
    }
}
