package moe.chenxy.miuiextra.hooker.systemui

import android.util.Log
import moe.chenxy.miuiextra.xposed.XposedRuntime

/**
 * SystemUI 进程内各子 Hooker 的统一安装入口，按配置决定装载哪些模块。
 *
 * @author Art_Chen
 * @since 2024-06-22
 */
object SystemUIMainHooker {
    fun onHook() {
        // 任意门抓屏中继：仅在总开关开启时安装（G1 已确认 SystemUI 持有 READ_FRAME_BUFFER）
        runCatching { AnyDoorCaptureHooker.onHook() }
            .onFailure { Log.w("Art_Chen", "[MainHooker] load AnyDoorCaptureHooker failed", it) }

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