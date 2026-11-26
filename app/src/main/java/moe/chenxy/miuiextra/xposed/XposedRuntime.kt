package moe.chenxy.miuiextra.xposed

import android.content.SharedPreferences
import android.util.Log
import io.github.libxposed.api.XposedModule
import moe.chenxy.miuiextra.data.prefs.DefaultSettings
import java.util.concurrent.ConcurrentHashMap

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

    /** 当前目标进程的 ClassLoader（本进程首个注入回调提供的 loader，之后不再覆盖） */
    @Volatile
    var classLoader: ClassLoader? = null
        private set

    /**
     * 由 [XposedModule] 生命周期回调调用。
     *
     * loader 只保留首个：system_server / SystemUI 会持续收到其它包的 `onPackageReady`
     * （实测 system_server 收到 com.tencent.mm、com.android.providers.settings 等），
     * 若每次覆盖，运行期反射就要靠父委派才能侥幸命中，属于隐患。
     */
    internal fun attach(module: XposedModule, loader: ClassLoader? = null) {
        moduleRef = module
        if (loader != null && classLoader == null) classLoader = loader
    }

    internal fun module(): XposedModule =
        moduleRef ?: throw IllegalStateException("XposedModule 尚未挂载")

    /** 远程 prefs 句柄缓存：按 group 只向框架索取一次，避免配置读取热路径反复跨进程取句柄 */
    private val remotePrefsCache = ConcurrentHashMap<String, SharedPreferences>(4)

    /** 读取模块 App 侧同步到框架的远程 SharedPreferences（hook 进程内只读） */
    fun remotePreferences(group: String): SharedPreferences? =
        remotePrefsCache[group] ?: runCatching { module().getRemotePreferences(group) }
            .getOrNull()?.also { remotePrefsCache[group] = it }

    /**
     * 读配置：远程配置缺少该键时回落到与 App 种子默认值同源的出厂值
     * （重装后远程配置为空时，开机即按默认配置生效）。
     *
     * `SharedPreferences#getXxx(key, def)` 本身在缺键时返回 def，无需 contains。
     */
    fun prefBoolean(group: String, key: String, def: Boolean): Boolean =
        prefBoolean(remotePreferences(group), key, def)

    fun prefInt(group: String, key: String, def: Int): Int =
        prefInt(remotePreferences(group), key, def)

    fun prefString(group: String, key: String, def: String): String =
        prefString(remotePreferences(group), key, def)

    fun prefBoolean(prefs: SharedPreferences?, key: String, def: Boolean): Boolean {
        val fallback = DefaultSettings.defaultBoolean(key, def)
        return prefs?.getBoolean(key, fallback) ?: fallback
    }

    fun prefInt(prefs: SharedPreferences?, key: String, def: Int): Int {
        val fallback = DefaultSettings.defaultInt(key, def)
        return prefs?.getInt(key, fallback) ?: fallback
    }

    fun prefString(prefs: SharedPreferences?, key: String, def: String): String {
        val fallback = DefaultSettings.defaultString(key, def)
        return prefs?.getString(key, fallback) ?: fallback
    }

    /** 面向目标进程的类加载器；未设置时回退到模块自身的 ClassLoader */
    fun loader(): ClassLoader =
        classLoader ?: XposedRuntime::class.java.classLoader!!

    fun log(message: String, tag: String = DEFAULT_TAG) {
        runCatching { module().log(Log.WARN, tag, message) }
            .onFailure { Log.w(tag, message) }
    }

    fun log(message: String, throwable: Throwable, tag: String = DEFAULT_TAG) {
        runCatching { module().log(Log.ERROR, tag, message, throwable) }
            .onFailure { Log.e(tag, message, throwable) }
    }
}
