package moe.chenxy.miuiextra.hooker

import com.highcapable.yukihookapi.YukiHookAPI
import com.highcapable.yukihookapi.YukiHookAPI.configs
import com.highcapable.yukihookapi.annotation.xposed.InjectYukiHookWithXposed
import com.highcapable.yukihookapi.hook.xposed.proxy.IYukiHookXposedInit
import de.robv.android.xposed.XSharedPreferences
import moe.chenxy.miuiextra.BuildConfig
import moe.chenxy.miuiextra.hooker.entity.MiuiHomeHook
import moe.chenxy.miuiextra.hooker.entity.SystemHooker
import moe.chenxy.miuiextra.hooker.entity.permission.PermissionCountdownRemover
import moe.chenxy.miuiextra.hooker.entity.systemui.SystemUIMainHooker
import moe.chenxy.miuiextra.hooker.entity.theme.PersonalAssistantThemeHooker
import moe.chenxy.miuiextra.hooker.entity.theme.ThemeManagerEnhanceHooker

@InjectYukiHookWithXposed
object HookEntry : IYukiHookXposedInit {
    private val mainPrefs = XSharedPreferences(BuildConfig.APPLICATION_ID, "chen_main_settings")

    override fun onHook() = YukiHookAPI.encase {
        mainPrefs.reload()
        loadSystem(SystemHooker)
        loadApp("com.android.systemui", SystemUIMainHooker)
        // launcher 侧转发 NavStubView 手势事件流，修复 app 内折线手势跟手断流
        loadApp("com.miui.home", MiuiHomeHook)
        // 主题破解：DRM 校验绕过见 ThemeDrmBypass，
        // system / home 侧分别在 SystemHooker / MiuiHomeHook 内挂载
        loadApp("com.android.thememanager", ThemeManagerEnhanceHooker)
        loadApp("com.miui.personalassistant", PersonalAssistantThemeHooker)
        // 去掉权限确认弹窗的读秒（无障碍 / 通知使用权 / 隐私授权等）
        loadApp("com.miui.securitycenter", PermissionCountdownRemover)
        loadApp("com.android.settings", PermissionCountdownRemover)
        loadApp("com.android.permissioncontroller", PermissionCountdownRemover)
        loadApp("com.xiaomi.misettings", PermissionCountdownRemover)
    }

    override fun onInit() = configs {
        isDebug = false
    }
}
