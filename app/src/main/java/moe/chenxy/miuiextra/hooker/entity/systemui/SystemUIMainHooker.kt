package moe.chenxy.miuiextra.hooker.entity.systemui

import android.util.Log
import com.highcapable.yukihookapi.hook.entity.YukiBaseHooker
import de.robv.android.xposed.XSharedPreferences
import moe.chenxy.miuiextra.BuildConfig

object SystemUIMainHooker : YukiBaseHooker() {
    override fun onHook() {
        val mainPrefs = XSharedPreferences(BuildConfig.APPLICATION_ID, "chen_main_settings")
        mainPrefs.reload()
        MiBlurCompatUtils.classLoader = this.appClassLoader

        // 音量条动效：音量面板位于 SystemUI 插件(miui.systemui.plugin)内，需经插件 ClassLoader 加载
        loadHooker(SystemUIPluginHook)

        // 手势条动画
        val homeHandleAnim = mainPrefs.getBoolean("chen_home_handle_anim", false)
        Log.w("Art_Chen", "[MainHooker] chen_home_handle_anim=$homeHandleAnim")
        if (homeHandleAnim) {
            runCatching { loadHooker(HomeHandleAnimatorHooker) }
                .onFailure { Log.w("Art_Chen", "[MainHooker] load HomeHandleAnimatorHooker failed", it) }
        }
    }
}
