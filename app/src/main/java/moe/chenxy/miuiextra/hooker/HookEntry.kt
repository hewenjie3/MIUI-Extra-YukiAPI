package moe.chenxy.miuiextra.hooker

import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import android.util.Log
import moe.chenxy.miuiextra.hooker.permission.PermissionCountdownRemover
import moe.chenxy.miuiextra.hooker.systemui.SystemUIMainHooker
import moe.chenxy.miuiextra.hooker.theme.PersonalAssistantThemeHooker
import moe.chenxy.miuiextra.hooker.theme.ThemeManagerEnhanceHooker
import moe.chenxy.miuiextra.xposed.XposedRuntime

/**
 * libxposed API 102 模块入口。
 *
 * 注意：不要在构造函数中执行任何 hook，必须等待 [onModuleLoaded] 之后框架完成挂载。
 *
 * @author Art_Chen
 * @since 2026-11-04
 */
class HookEntry : XposedModule() {

    private val loadedPackages = HashSet<String>(8)

    /**
     * 当前进程所属包名（取自 [ModuleLoadedParam.processName]，去子进程后缀）。
     *
     * `onPackageReady` 的 packageName 是本进程「加载了哪个包」，不等于本进程身份：
     * 实测 SystemUI 打开设置页时会收到 `package ready: com.android.settings`，
     * 若不做归属校验就会把 settings 的 Hook 装进 SystemUI。
     */
    @Volatile
    private var processPackage: String? = null

    private companion object {
        const val TAG = "Art_Chen"
    }

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        XposedRuntime.attach(this)
        processPackage = param.processName.substringBefore(':')
        Log.i(TAG, "[HookEntry] loaded, process=${param.processName}, systemServer=${param.isSystemServer}")
    }

    override fun onSystemServerStarting(param: XposedModuleInterface.SystemServerStartingParam) {
        XposedRuntime.attach(this, param.classLoader)
        Log.i(TAG, "[HookEntry] system_server starting")
        runCatching { SystemHooker.onHook() }
            .onFailure { XposedRuntime.log("[HookEntry] system_server hook failed", it) }
    }

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        XposedRuntime.attach(this, param.classLoader)
        val packageName = param.packageName
        Log.i(TAG, "[HookEntry] package ready: $packageName")
        // 只处理本进程所属包：其它包的 ready 回调仅用于设置 ClassLoader
        val ownPackage = processPackage
        if (ownPackage != null && packageName != ownPackage) return
        if (!loadedPackages.add(packageName)) return
        runCatching { dispatch(packageName) }
            .onFailure { XposedRuntime.log("[HookEntry] $packageName hook failed", it) }
    }

    private fun dispatch(packageName: String) {
        when (packageName) {
            "com.android.systemui" -> SystemUIMainHooker.onHook()
            "com.android.thememanager" -> ThemeManagerEnhanceHooker.onHook()
            "com.miui.personalassistant" -> PersonalAssistantThemeHooker.onHook()
            "com.miui.securitycenter",
            "com.android.settings",
            "com.android.permissioncontroller",
            "com.xiaomi.misettings" -> PermissionCountdownRemover.onHook()
        }
    }
}
