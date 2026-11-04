package moe.chenxy.miuiextra.xposed

import android.content.SharedPreferences
import android.util.Log
import io.github.libxposed.api.XposedModule

/**
 * libxposed API 102 运行时上下文。
 *
 * 模块入口在生命周期回调中把 [XposedModule] 与目标进程的 ClassLoader 注入到这里，
 * 供反射查找、远程配置读取和日志输出复用。
 *
 * @author Art_Chen
 * @since 2026-11-04
 */
object XposedRuntime {

    private const val DEFAULT_TAG = "Art_Chen"

    @Volatile
    private var moduleRef: XposedModule? = null

    /** 当前目标进程的 ClassLoader（system_server 或目标应用） */
    @Volatile
    var classLoader: ClassLoader? = null

    @Volatile
    private var defaultClassLoader: ClassLoader? = null

    /** 由 [XposedModule] 生命周期回调调用 */
    internal fun attach(module: XposedModule, loader: ClassLoader? = null) {
        moduleRef = module
        if (loader != null) {
            classLoader = loader
            if (defaultClassLoader == null) defaultClassLoader = loader
        }
    }

    internal fun module(): XposedModule =
        moduleRef ?: throw IllegalStateException("XposedModule 尚未挂载")

    /** 读取模块 App 侧同步到框架的远程 SharedPreferences（hook 进程内只读） */
    fun remotePreferences(group: String): SharedPreferences? =
        runCatching { module().getRemotePreferences(group) }.getOrNull()

    /** 面向目标进程的类加载器；未设置时回退到模块自身的 ClassLoader */
    fun loader(): ClassLoader =
        classLoader ?: defaultClassLoader ?: XposedRuntime::class.java.classLoader!!

    fun log(message: String, tag: String = DEFAULT_TAG) {
        runCatching { module().log(Log.WARN, tag, message) }
            .onFailure { Log.w(tag, message) }
    }

    fun log(message: String, throwable: Throwable, tag: String = DEFAULT_TAG) {
        runCatching { module().log(Log.ERROR, tag, message, throwable) }
            .onFailure { Log.e(tag, message, throwable) }
    }
}
