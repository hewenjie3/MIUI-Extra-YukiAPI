package moe.chenxy.miuiextra.hooker.theme

import android.util.Log
import moe.chenxy.miuiextra.data.prefs.DefaultSettings
import moe.chenxy.miuiextra.xposed.Reflect
import moe.chenxy.miuiextra.xposed.XposedRuntime
import moe.chenxy.miuiextra.xposed.intercept

/**
 * 主题 DRM 校验绕过（整合自 WhatIsThis 模块，适配 HyperOS4 全系版本）。
 *
 * 核心设计：不 hook 主题商店内部类（OS 每个版本都会混淆改名），而是直接 hook
 * boot classpath 上的 framework 层 [miui.drm.DrmManager]——所有校验路径
 * （应用主题时的 check rights、系统定期校验的 ThemeReceiver#validateTheme、
 * 图标包 / 字体校验）的最终出口都是它。该 API 自 MIUI 6 起签名稳定，
 * 与 ThemeManager 应用版本无关，天然兼容 OS4 所有主题管理版本。
 *
 * Author: Art_Chen
 * Date: 2026-10-22
 */
object ThemeDrmBypass {

    private const val TAG = "Art_Chen"
    private const val DRM_MANAGER_CLASS = "miui.drm.DrmManager"
    private const val PREFS_MAIN = "chen_main_settings"
    private const val KEY_THEME_COMPAT = "theme_compatible_enabled"

    /** 每个进程只安装一次 */
    @Volatile
    private var installed = false

    /**
     * 开关在每次校验调用时实时读取。
     *
     * 不在安装时判断：system_server 启动极早，若此时远程配置尚未就绪，
     * 条件安装会导致本次开机内所有 DRM 校验失效（表现为主题/图标在系统
     * 定时校验后被还原）。常驻 hook + 调用时判断可彻底规避该时序问题。
     *
     * 读取链路异常（远程配置镜像尚未就绪）时回落到与 App 种子默认值同源的出厂值，
     * 不得回落为 false：否则本次开机内所有 DRM 校验失效，主题会被系统定时校验还原。
     */
    fun isEnabled(): Boolean =
        runCatching { XposedRuntime.prefBoolean(PREFS_MAIN, KEY_THEME_COMPAT, false) }
            .onFailure { Log.w(TAG, "[ThemeCompat] read switch failed: $it") }
            .getOrDefault(DefaultSettings.defaultBoolean(KEY_THEME_COMPAT, false))

    /** DRM_SUCCESS 枚举常量（反射获取，避免编译期依赖 framework） */
    val drmSuccess: Any? by lazy {
        runCatching {
            val drmResultClass = Reflect.loadClass("$DRM_MANAGER_CLASS\$DrmResult")
            Reflect.getStaticObjectField(drmResultClass, "DRM_SUCCESS")
        }.onFailure { Log.w(TAG, "[ThemeCompat] resolve DRM_SUCCESS failed: $it") }
            .getOrNull()
    }

    /**
     * 安装 DRM 绕过 hook：
     * 1. [DrmManager.isLegal] 全部重载 → 保留原方法副作用，仅改写返回值
     * 2. [DrmManager.isSupportAd] → false，[DrmManager.setSupportAd] → 拦截为空操作
     * 3. [ThemeReceiver.validateTheme] → 跳过系统定时校验
     */
    fun install() {
        if (installed) return
        installed = true
        runCatching {
            val drmClass = Reflect.loadClass(DRM_MANAGER_CLASS)

            // 按方法名匹配全部重载，不锁定参数签名，对 OS4 各版本均生效
            Reflect.declaredMethods(drmClass, "isLegal").forEach { method ->
                method.intercept { chain ->
                    val result = chain.proceed()
                    if (!isEnabled()) return@intercept result
                    // 优先使用启动时反射到的常量；失败时按返回类型枚举兜底
                    val success = drmSuccess ?: runCatching {
                        (chain.executable as? java.lang.reflect.Method)?.returnType?.enumConstants
                            ?.firstOrNull { (it as? Enum<*>)?.name == "DRM_SUCCESS" }
                    }.getOrNull()
                    success ?: result
                }
            }

            // 广告支持开关：读取返回 false / 写入拦截
            Reflect.declaredMethods(drmClass, "isSupportAd").forEach { method ->
                method.intercept { chain ->
                    val result = chain.proceed()
                    if (isEnabled()) false else result
                }
            }
            Reflect.declaredMethods(drmClass, "setSupportAd").forEach { method ->
                method.intercept { chain ->
                    // void 方法直接返回即跳过原方法
                    if (isEnabled()) null else chain.proceed()
                }
            }

            // 双保险：跳过 framework 的定时 DRM 校验本身。
            // 仅拦截 ThemeReceiver 的周期性校验，不影响用户手动切换/删除主题。
            runCatching {
                val receiverClass = Reflect.loadClass("miui.drm.ThemeReceiver")
                Reflect.declaredMethods(receiverClass, "validateTheme").forEach { method ->
                    method.intercept { chain ->
                        if (!isEnabled()) return@intercept chain.proceed()
                        Log.i(TAG, "[ThemeCompat] skip periodic DRM validation")
                        null
                    }
                }
            }.onFailure { Log.w(TAG, "[ThemeCompat] ThemeReceiver hook failed: $it") }
            Log.w(TAG, "[ThemeCompat] DrmManager bypass installed")
        }.onFailure { Log.w(TAG, "[ThemeCompat] DrmManager bypass failed: $it") }
    }
}
