package moe.chenxy.miuiextra.hooker.entity.theme

import android.util.Log
import moe.chenxy.miuiextra.xposed.MethodHookParam
import moe.chenxy.miuiextra.xposed.XC_MethodHook
import moe.chenxy.miuiextra.xposed.XC_MethodReplacement
import moe.chenxy.miuiextra.xposed.XposedBridge
import moe.chenxy.miuiextra.xposed.XposedHelpers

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

    /** 每个进程只安装一次 */
    @Volatile
    private var installed = false

    /** DRM_SUCCESS 枚举常量（反射获取，避免编译期依赖 framework） */
    val drmSuccess: Any? by lazy {
        runCatching {
            val drmResultClass = Class.forName("$DRM_MANAGER_CLASS\$DrmResult")
            XposedHelpers.getStaticObjectField(drmResultClass, "DRM_SUCCESS")
        }.onFailure { Log.w(TAG, "[ThemeCompat] resolve DRM_SUCCESS failed: $it") }
            .getOrNull()
    }

    /**
     * 安装 DRM 绕过 hook：
     * 1. [DrmManager.isLegal] 全部重载 → after 强制返回 DRM_SUCCESS
     *    （与 WhatIsThis 相同的 after 方式，保留原方法副作用，仅改写结果）
     * 2. [DrmManager.isSupportAd] → false，[DrmManager.setSupportAd] → 拦截为空操作
     */
    fun install() {
        if (installed) return
        installed = true
        runCatching {
            val drmClass = Class.forName(DRM_MANAGER_CLASS)

            // 按方法名匹配全部重载，不锁定参数签名，对 OS4 各版本均生效
            XposedBridge.hookAllMethods(drmClass, "isLegal", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    drmSuccess?.let { param.result = it }
                }
            })

            // 广告支持开关：读取返回 false / 写入拦截
            XposedBridge.hookAllMethods(
                drmClass, "isSupportAd", XC_MethodReplacement.returnConstant(false)
            )
            XposedBridge.hookAllMethods(drmClass, "setSupportAd", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    // void 方法在 before 中 setResult 即跳过原方法
                    param.result = null
                }
            })
            Log.w(TAG, "[ThemeCompat] DrmManager bypass installed")
        }.onFailure { Log.w(TAG, "[ThemeCompat] DrmManager bypass failed: $it") }
    }
}
