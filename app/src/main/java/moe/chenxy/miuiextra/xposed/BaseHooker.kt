package moe.chenxy.miuiextra.xposed

import android.app.Application
import android.content.Context
import android.content.res.Resources

/**
 * Hook 入口基类，替代 YukiHookAPI 的 YukiBaseHooker。
 *
 * 保留 `loadHooker` 的嵌套加载语义，并提供目标进程的 ClassLoader / Context / Resources。
 *
 * @author Art_Chen
 * @since 2026-11-04
 */
abstract class BaseHooker {

    private var classLoaderOverride: ClassLoader? = null

    /** 当前 Hooker 使用的 ClassLoader，可被插件侧 Hook 覆盖（如 SystemUI 插件） */
    var appClassLoader: ClassLoader
        get() = classLoaderOverride ?: XposedRuntime.loader()
        set(value) {
            classLoaderOverride = value
        }

    /** 目标应用 Context；system_server 中不可用 */
    val appContext: Context
        get() = currentApplication() ?: error("appContext 尚未就绪")

    /** 目标应用 Resources；system_server 中不可用 */
    val appResources: Resources
        get() = appContext.resources

    /** 在此完成具体的 hook 注册 */
    abstract fun onHook()

    internal fun start() {
        onHook()
    }

    protected fun loadHooker(hooker: BaseHooker) {
        hooker.start()
    }

    protected fun String.toClass(): Class<*> = Class.forName(this, false, appClassLoader)

    protected fun String.toClass(classLoader: ClassLoader?): Class<*> =
        Class.forName(this, false, classLoader ?: appClassLoader)

    protected fun String.toClassOrNull(): Class<*>? = runCatching { toClass() }.getOrNull()

    protected fun String.toClassOrNull(classLoader: ClassLoader?): Class<*>? =
        runCatching { toClass(classLoader) }.getOrNull()

    private fun currentApplication(): Application? = runCatching {
        val activityThread = Class.forName("android.app.ActivityThread")
        activityThread.getMethod("currentApplication").invoke(null) as? Application
    }.getOrNull()
}
