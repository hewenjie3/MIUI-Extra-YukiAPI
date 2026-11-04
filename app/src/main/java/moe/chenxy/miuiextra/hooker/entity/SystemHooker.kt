package moe.chenxy.miuiextra.hooker.entity

import moe.chenxy.miuiextra.BuildConfig
import moe.chenxy.miuiextra.hooker.entity.framework.SystemGestureRelayHooker
import moe.chenxy.miuiextra.hooker.entity.framework.VibratorMapHooker
import moe.chenxy.miuiextra.hooker.entity.theme.ThemeDrmBypass
import moe.chenxy.miuiextra.xposed.BaseHooker
import moe.chenxy.miuiextra.xposed.XSharedPreferences

/**
 * system_server 侧 Hook 入口。
 *
 * 仅保留对外公开的功能：震动重映射、手势条事件中继、主题 DRM 破解。
 *
 * @author Art_Chen
 * @since 2026-10-20
 */
object SystemHooker : BaseHooker() {

    private val mainPrefs = XSharedPreferences(BuildConfig.APPLICATION_ID, "chen_main_settings")

    override fun onHook() {
        // 震动重映射
        loadHooker(VibratorMapHooker)
        // 手势事件中继（system_server 端），配合 SystemUI 侧 ChenInputEventDispatcher
        // 实现手势条全场景（应用内）跟手
        loadHooker(SystemGestureRelayHooker)

        // 主题破解：绕过 framework DRM 校验，防止第三方主题被系统自动还原
        mainPrefs.reload()
        if (mainPrefs.getBoolean("theme_compatible_enabled", false)) {
            ThemeDrmBypass.install()
        }
    }
}
