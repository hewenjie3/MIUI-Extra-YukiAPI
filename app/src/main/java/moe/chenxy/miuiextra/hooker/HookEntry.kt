package moe.chenxy.miuiextra.hooker

import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import android.util.Log
import moe.chenxy.miuiextra.hooker.media.AnyDoorCollectorInstaller
import moe.chenxy.miuiextra.hooker.permission.PermissionCountdownRemover
import moe.chenxy.miuiextra.hooker.systemui.SystemUIMainHooker
import moe.chenxy.miuiextra.hooker.theme.PersonalAssistantThemeHooker
import moe.chenxy.miuiextra.hooker.theme.ThemeManagerEnhanceHooker
import moe.chenxy.miuiextra.data.prefs.AnyDoorSettings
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

    /** 当前进程完整进程名（含子进程后缀），用于区分主进程与 `:push` 等子进程 */
    @Volatile
    private var processName: String? = null

    private companion object {
        const val TAG = "Art_Chen"
    }

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        XposedRuntime.attach(this)
        processName = param.processName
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
        val packageName = param.packageName
        // ClassLoader 只接受本进程所属包：框架会把其它包的 ready 回调也派发进来
        // （实测 SystemUI 收到 com.android.settings），若首个回调恰好是别的包，
        // 会把 XposedRuntime.classLoader 钉死为错误 loader，系统类反射只能靠父委派侥幸命中
        val ownPackage = processPackage
        if (ownPackage != null && packageName != ownPackage) {
            Log.i(TAG, "[HookEntry] ignore foreign package ready: $packageName")
            return
        }
        XposedRuntime.attach(this, param.classLoader)
        Log.i(TAG, "[HookEntry] package ready: $packageName")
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
        installAnyDoorIfTarget(packageName)
    }

    /**
     * 任意门采集注入：仅主进程、且当前包在 `anydoor_target_list` 内时才安装。
     *
     * 子进程不安装，避免同一份候选在多个进程重复注册 provider；
     * 列表外的应用不加载任何采集类，零开销。
     */
    private fun installAnyDoorIfTarget(packageName: String) {
        if (processName != packageName) return
        val raw = XposedRuntime.prefString(
            AnyDoorSettings.PREFS_MAIN,
            AnyDoorSettings.KEY_TARGET_LIST,
            AnyDoorSettings.DEFAULT_TARGET_LIST,
        )
        if (packageName in AnyDoorSettings.parseTargets(raw)) {
            AnyDoorCollectorInstaller.install()
        }
    }
}