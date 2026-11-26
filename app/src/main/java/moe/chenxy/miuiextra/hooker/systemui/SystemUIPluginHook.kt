package moe.chenxy.miuiextra.hooker.systemui

import android.os.Handler
import android.os.Looper
import android.util.Log
import moe.chenxy.miuiextra.xposed.Reflect
import moe.chenxy.miuiextra.xposed.XposedRuntime
import moe.chenxy.miuiextra.xposed.intercept
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 捕获 HyperOS4 SystemUI 插件(miui.systemui.plugin)的 ClassLoader，并在其中安装插件侧 Hook。
 *
 * HyperOS4 原生插件加载架构：
 * `PluginInstance$PluginFactory#createClassLoader()` 会先从静态表
 * `PluginInstanceInjector.sClassLoaders`（Map<插件包名, ClassLoader>）中取插件 ClassLoader，
 * 命中则直接复用；未命中才自建并回填。因此这里以 `createClassLoader()` 为主路径——命中点即在
 * 插件 ClassLoader 创建入口，拿到的 ClassLoader 稳定且被后续插件实例复用。
 *
 * 同时以轮询 `sClassLoaders` 作为兜底路径，覆盖主路径未被触发（如插件早于本 Hook 安装、
 * 或该版本未走 createClassLoader）的启动时序。捕获成功即永久停止轮询，无持续开销。
 *
 * 与旧实现（Hook `PluginInstance#loadPlugin` 后反射调用 `getPackage()`）的区别：
 * HyperOS4 的 PluginInstance 已无 `getPackage()`（更名为 `packageName`/`getPackageName()`），
 * 旧实现会抛 `NoSuchMethodError` 导致音量动效 Hook 完全失效。
 *
 * @author Chen
 * @since 2026-10-23
 */
object SystemUIPluginHook {

    private const val TAG = "Art_Chen"

    /** 探针类：仅存在于 MIUI SystemUI 插件中，用于判定某 ClassLoader 是否为音量面板插件加载器 */
    private const val PROBE_CLASS = "com.android.systemui.miui.volume.VolumePanelViewController"

    /** MIUI 插件 ClassLoader 静态注册表 */
    private const val INJECTOR_CLASS = "com.miui.systemui.plugin.PluginInstanceInjector"

    /** 安装守卫：createClassLoader 拦截（插件线程）与 sClassLoaders 轮询（主线程）可能并发进入 */
    private val installed = AtomicBoolean(false)

    fun onHook() {
        Log.w(TAG, "[PluginHook] onHook start")

        // 主路径：原生插件 ClassLoader 创建入口
        runCatching {
            val factoryClass =
                Reflect.loadClass("com.android.systemui.shared.plugins.PluginInstance\$PluginFactory")
            val method = Reflect.findMethod(factoryClass, "createClassLoader")
            method.intercept { chain ->
                val result = chain.proceed()
                if (result is ClassLoader) {
                    runCatching { installPluginHooker(result) }
                        .onFailure { Log.w(TAG, "[PluginHook] capture from createClassLoader failed", it) }
                }
                result
            }
            Log.w(TAG, "[PluginHook] createClassLoader hooked")
        }.onFailure { Log.w(TAG, "[PluginHook] hook createClassLoader failed", it) }

        // 兜底路径：轮询静态表 sClassLoaders（捕获成功即停止）
        val handler = Handler(Looper.getMainLooper())
        val poll = object : Runnable {
            private var attempts = 0
            override fun run() {
                if (installed.get()) return
                captureFromInjector()
                if (installed.get()) return
                attempts++
                // 兜底仅覆盖启动时序：40s 内未捕获即放弃，避免常驻轮询
                if (attempts >= 20) return
                handler.postDelayed(this, 2000L)
            }
        }
        handler.postDelayed(poll, 1000L)
    }

    /**
     * 安装插件侧 Hook（幂等）。
     *
     * 仅校验 ClassLoader 能否加载音量面板探针类，不读取功能开关——开关状态由
     * [ChenVolumePanelAnimator] 在每次触发时实时判定，从而「重启手机 / 重启 SystemUI /
     * 运行中切换」三类场景行为完全一致。
     */
    private fun installPluginHooker(loader: ClassLoader) {
        if (installed.get()) return
        if (!canLoadProbe(loader)) return
        // 先验证探针再 CAS：探针失败不占用安装名额，避免并发路径被误拦
        if (!installed.compareAndSet(false, true)) return
        Log.w(TAG, "[PluginHook] plugin loader captured: $loader")
        try {
            ChenVolumePanelAnimator.classLoader = loader
            ChenVolumePanelAnimator.onHook()
        } catch (t: Throwable) {
            // 安装失败必须回滚：否则兜底轮询会被 installed=true 提前终止，
            // 本进程内音量动效将永久不可用且不再重试
            ChenVolumePanelAnimator.classLoader = null
            installed.set(false)
            Log.w(TAG, "[PluginHook] install volume hooker failed, will retry", t)
        }
    }

    /** 从 PluginInstanceInjector.sClassLoaders 静态表中找出插件 ClassLoader */
    private fun captureFromInjector() {
        val injector = runCatching {
            Reflect.loadClass(
                INJECTOR_CLASS,
                XposedRuntime.classLoader ?: javaClass.classLoader
            )
        }.getOrNull() ?: return

        runCatching {
            val field = injector.getDeclaredField("sClassLoaders").apply { isAccessible = true }
            val map = field.get(null) as? Map<*, *> ?: return
            for (value in map.values) {
                val loader = value as? ClassLoader ?: continue
                installPluginHooker(loader)
                if (installed.get()) return
            }
        }.onFailure { Log.w(TAG, "[PluginHook] read sClassLoaders failed", it) }
    }

    private fun canLoadProbe(loader: ClassLoader): Boolean =
        runCatching { loader.loadClass(PROBE_CLASS); true }.getOrDefault(false)
}
