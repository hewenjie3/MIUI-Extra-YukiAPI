package moe.chenxy.miuiextra.data.prefs

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.util.Log
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import java.util.concurrent.Executors

/**
 * 把模块 App 的配置异步镜像到 libxposed 框架的远程 SharedPreferences。
 *
 * libxposed API 102 下，被注入进程无法直接读取模块私有目录，必须由框架中转；
 * hook 侧通过 `XposedInterface.getRemotePreferences(group)` 读取。commit 在单线程
 * worker 上串行执行，镜像可能晚于 [PrefsLiveSync] 广播到达，仅作兜底值使用。
 *
 * @author Art_Chen
 * @since 2026-11-04
 */
object RemotePrefsSync : XposedServiceHelper.OnServiceListener {

    private const val TAG = "Art_Chen"

    /** 与 hook 侧读取时使用的 group 名保持一致 */
    private val GROUPS = arrayOf(
        "chen_main_settings",
        "chen_vibrator_settings",
        "chen_vibrator_effect_settings",
    )

    @Volatile
    private var service: XposedService? = null

    private var appContext: Context? = null

    /** SharedPreferences 内部用弱引用保存监听器，这里持有强引用避免被回收 */
    private val listeners = ArrayList<SharedPreferences.OnSharedPreferenceChangeListener>(GROUPS.size)

    @Volatile
    private var initialized = false

    /** 单线程串行推送：监听回调在主线程，跨进程 commit 必须移出主线程且保持写入顺序 */
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "RemotePrefsSync") }

    fun init(context: Context) {
        if (initialized) return
        initialized = true
        appContext = context.applicationContext
        GROUPS.forEach { group ->
            val prefs = context.getSharedPreferences(group, Context.MODE_PRIVATE)
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { changed, key ->
                if (key != null) {
                    val changedKey: String = key
                    worker.execute { pushKey(group, changed, changedKey) }
                }
            }
            listeners.add(listener)
            prefs.registerOnSharedPreferenceChangeListener(listener)
        }
        if (!bindServiceListener()) {
            // 框架服务可能尚未就绪：延迟重试一次，避免镜像链路永久缺失。
            // 用主线程的延迟任务而不是在 worker 内 sleep，避免阻塞配置推送队列
            Handler(Looper.getMainLooper()).postDelayed({
                if (service == null && !bindServiceListener()) {
                    Log.w(TAG, "[RemotePrefs] register service listener retry failed")
                }
            }, 2000L)
        }
    }

    /** 注册 libxposed 服务监听；失败时由调用方安排重试 */
    private fun bindServiceListener(): Boolean =
        runCatching { XposedServiceHelper.registerListener(this) }
            .onFailure { Log.w(TAG, "[RemotePrefs] register service listener failed", it) }
            .isSuccess

    override fun onServiceBind(service: XposedService) {
        this.service = service
        Log.i(TAG, "[RemotePrefs] libxposed service bound")
        worker.execute { pushAll() }
    }

    override fun onServiceDied(service: XposedService) {
        if (this.service === service) this.service = null
    }

    /** libxposed 服务是否已绑定：设置页据此展示模块连接状态 */
    fun isServiceBound(): Boolean = service != null

    private fun pushAll() {
        val context = appContext ?: return
        GROUPS.forEach { group ->
            push(group, context.getSharedPreferences(group, Context.MODE_PRIVATE))
        }
    }

    /** 单个 key 变化时只推送该 key，避免每次写入都做全量镜像 */
    private fun pushKey(group: String, prefs: SharedPreferences, key: String) {
        val service = service ?: return
        val value = prefs.all[key] ?: return
        runCatching {
            val editor = service.getRemotePreferences(group).edit()
            putValue(editor, key, value)
            editor.commit()
        }.onFailure { Log.w(TAG, "[RemotePrefs] sync $group/$key failed", it) }
    }

    private fun push(group: String, prefs: SharedPreferences) {
        val service = service
        val values = prefs.all
        if (service == null) return
        if (values.isEmpty()) return
        runCatching {
            val editor = service.getRemotePreferences(group).edit()
            values.forEach { (key, value) -> if (value != null) putValue(editor, key, value) }
            editor.commit()
        }.onFailure { Log.w(TAG, "[RemotePrefs] sync $group failed", it) }
    }

    /** 按值类型写入远程配置；不支持的类型直接跳过 */
    private fun putValue(editor: SharedPreferences.Editor, key: String, value: Any) {
        when (value) {
            is Boolean -> editor.putBoolean(key, value)
            is Int -> editor.putInt(key, value)
            is Long -> editor.putLong(key, value)
            is Float -> editor.putFloat(key, value)
            is String -> editor.putString(key, value)
            is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toSet())
        }
    }
}
