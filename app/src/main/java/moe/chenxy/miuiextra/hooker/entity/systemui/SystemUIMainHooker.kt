package moe.chenxy.miuiextra.hooker.entity.systemui

import android.util.Log
import moe.chenxy.miuiextra.xposed.XposedRuntime

object SystemUIMainHooker {
    fun onHook() {
        // 音量条动效：音量面板位于 SystemUI 插件(miui.systemui.plugin)内，需经插件 ClassLoader 加载
        SystemUIPluginHook.onHook()

        // 手势条动画：远程配置未下发时按出厂默认（开启）安装，避免重装后首次开机不生效
        val homeHandleAnim =
            XposedRuntime.prefBoolean("chen_main_settings", "chen_home_handle_anim", false)
        Log.w("Art_Chen", "[MainHooker] chen_home_handle_anim=$homeHandleAnim")
        if (homeHandleAnim) {
            runCatching { HomeHandleAnimatorHooker.onHook() }
                .onFailure { Log.w("Art_Chen", "[MainHooker] load HomeHandleAnimatorHooker failed", it) }
        }
    }
}
