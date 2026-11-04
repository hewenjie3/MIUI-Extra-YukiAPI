package moe.chenxy.miuiextra.hooker.entity.theme

import android.content.Intent
import android.util.Log
import android.view.View
import android.widget.FrameLayout
import moe.chenxy.miuiextra.xposed.BaseHooker
import moe.chenxy.miuiextra.xposed.toClass
import moe.chenxy.miuiextra.xposed.MethodHookParam
import moe.chenxy.miuiextra.xposed.XC_MethodHook
import moe.chenxy.miuiextra.xposed.XC_MethodReplacement
import moe.chenxy.miuiextra.xposed.XposedBridge
import moe.chenxy.miuiextra.xposed.XSharedPreferences
import moe.chenxy.miuiextra.BuildConfig
import java.io.File

/**
 * 主题商店（com.android.thememanager）增强 Hooker，整合自 WhatIsThis。
 *
 * 核心校验绕过见 [ThemeDrmBypass]（framework 层，跨版本稳定）；
 * 本类仅做 best-effort 的商店 UI / 模型增广：已购标记、隐藏广告卡片、
 * 划线价置 0——全部 runCatching 隔离，类名在个别版本不存在时自动跳过，
 * 不影响核心功能。
 *
 * Author: Art_Chen
 * Date: 2026-10-22
 */
object ThemeManagerEnhanceHooker : BaseHooker() {

    private const val TAG = "Art_Chen"
    private val mainPrefs = XSharedPreferences(BuildConfig.APPLICATION_ID, "chen_main_settings")

    override fun onHook() {
        mainPrefs.reload()
        if (!mainPrefs.getBoolean("theme_compatible_enabled", false)) return

        hookDrmService()
        hookOnlineResourceBought()
        hookLargeIconRightsFile()
        hookDiscountPriceView()
        hookLargeIconRecommendHolder()
        hookAdInfoResponse()
        hookMamlPaidWidget()
        hideAdViewHolders()
        hookThemeTaskReceiver()
    }

    /**
     * DrmService#q(Resource) → 强制返回 DRM_SUCCESS。
     *
     * 该方法是商店 / 详情页对主题 / 图标 / 字体 / 小组件做「是否已获得授权」判定的
     * 统一出口（即日志 tag=theme 的 "check rights isLegal:"）。
     *
     * 注意：这里刻意不使用 [ThemeDrmBypass] 全局强制 framework 的
     * DrmManager#isLegal —— ApplyLargeIconTask 会以一个空 Resource 直接调用
     * isLegal，并依赖其返回「非 DRM_SUCCESS」才进入本地图标应用分支；一旦全局
     * 强制 isLegal=DRM_SUCCESS，图标应用会被判为无需处理而失败。
     */
    private fun hookDrmService() {
        runCatching {
            val success = ThemeDrmBypass.drmSuccess ?: return
            val clazz = "com.android.thememanager.controller.online.DrmService".toClass()
            clazz.declaredMethods.filter {
                it.name == "q" && it.returnType.name.contains("DrmResult")
            }.forEach { method ->
                XposedBridge.hookMethod(method, XC_MethodReplacement.returnConstant(success))
            }
        }.onFailure { Log.w(TAG, "[ThemeCompat] DrmService#q hook failed: $it") }
    }

    /**
     * OnlineResourceDetail#toResource → after 将 bought 字段强制为 true。
     *  主题已全免费，标记为已购使商店允许直接应用（WhatIsThis 同款语义）。
     */
    private fun hookOnlineResourceBought() {
        runCatching {
            val clazz = "com.android.thememanager.detail.theme.model.OnlineResourceDetail".toClass()
            XposedBridge.hookAllMethods(clazz, "toResource", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.thisObject == null) return
                    runCatching {
                        val field = param.thisObject.javaClass.getDeclaredField("bought")
                        field.isAccessible = true
                        field.set(param.thisObject, true)
                    }
                }
            })
        }.onFailure { Log.w(TAG, "[ThemeCompat] toResource hook failed: $it") }
    }

    /**
     * ThemeTaskReceiver#onReceive → before 拦截框架 DRM 校验失败后派发的
     * CLEAR_THEME_RUNTIME_DATA 广播，跳过 RestoreDefault，避免自定义主题 /
     * 图标 / 字体 / 小组件在一段时间后被系统还原为默认配置。
     *
     * 该广播由 framework 的 miui.drm.ThemeReceiver#validateTheme 校验失败时发出，
     * 在 thememanager 进程内携带 drm_delete_path 触发 RestoreDefault#q。
     * 这里只拦截该 action，不影响正常的主题导入 / 删除流程。
     */
    private fun hookThemeTaskReceiver() {
        runCatching {
            val clazz = "com.android.thememanager.service.ThemeTaskReceiver".toClass()
            XposedBridge.hookAllMethods(clazz, "onReceive", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val intent = (param.args.getOrNull(1) as? Intent) ?: return
                    if (intent.action == "miui.intent.action.CLEAR_THEME_RUNTIME_DATA") {
                        Log.w(
                            TAG,
                            "[ThemeCompat] block CLEAR_THEME_RUNTIME_DATA, skip RestoreDefault"
                        )
                        param.result = null
                    }
                }
            })
        }.onFailure { Log.w(TAG, "[ThemeCompat] ThemeTaskReceiver hook failed: $it") }
    }

    /**
     * MODIFIED: ApplyLargeIconTask 构造器 → after 自动创建 largeicons 授权文件
     *  （WhatIsThis 同款 LargeIcon 机制）。
     *
     * ApplyLargeIconTask 在应用图标包时会检查 `<productId>-largeicons.mra`
     * 授权文件是否存在（"rightPath is null or rightPath file not exist →
     * Apply Failed"），缺失即配置失败。DRM 合法性本身由 [ThemeDrmBypass]
     * 全局强制 DRM_SUCCESS，此处只需保证空授权文件存在即可通过校验。
     */
    private fun hookLargeIconRightsFile() {
        runCatching {
            val resourceClass =
                "com.android.thememanager.basemodule.resource.model.Resource".toClass()
            val taskClass = "com.android.thememanager.util.ApplyLargeIconTask".toClass()
            val getProductId = resourceClass.getMethod("getProductId")
            taskClass.declaredConstructors.forEach { ctor ->
                XposedBridge.hookMethod(ctor, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        runCatching {
                            // 优先从构造参数中取 Resource，兼容字段名混淆变化
                            val resource = param.args.firstOrNull { it != null && resourceClass.isInstance(it) }
                                ?: param.thisObject!!.javaClass.declaredFields
                                    .firstOrNull { it.type == resourceClass }
                                    ?.let { field ->
                                        field.isAccessible = true
                                        field.get(param.thisObject)
                                    }
                                ?: return
                            val productId = getProductId.invoke(resource) as? String
                            if (productId.isNullOrEmpty()) return
                            val rightsDir = File(
                                "/storage/emulated/0/Android/data/com.android.thememanager" +
                                    "/files/MIUI/theme/.data/rights/theme/"
                            )
                            if (!rightsDir.exists() && !rightsDir.mkdirs()) {
                                Log.w(TAG, "[ThemeCompat] create rights dir failed: $rightsDir")
                                return
                            }
                            val rightsFile = File(rightsDir, "$productId-largeicons.mra")
                            if (!rightsFile.exists() && rightsFile.createNewFile()) {
                                Log.w(TAG, "[ThemeCompat] created largeicons rights file: $rightsFile")
                            }
                        }
                    }
                })
            }
        }.onFailure { Log.w(TAG, "[ThemeCompat] LargeIcon rights file hook failed: $it") }
    }

    /**
     * DiscountPriceView 中 (int,int) 签名的方法 → before 将两个价格参数
     *  全部置 0，隐藏划线价（WhatIsThis 同款语义）。
     */
    private fun hookDiscountPriceView() {
        runCatching {
            val clazz = "com.android.thememanager.basemodule.views.DiscountPriceView".toClass()
            clazz.declaredMethods.filter {
                it.parameterCount == 2 && it.parameterTypes.all { t -> t == Int::class.javaPrimitiveType }
            }.forEach { method ->
                XposedBridge.hookMethod(method, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        param.args[0] = 0
                        param.args[1] = 0
                    }
                })
            }
        }.onFailure { Log.w(TAG, "[ThemeCompat] DiscountPriceView hook failed: $it") }
    }

    /**
     * LargeIconDetailRecommendViewHolder 中 (int) 签名的方法 → before
     *  将参数置 0（WhatIsThis 同款语义，去除推荐位价格显示）。
     */
    private fun hookLargeIconRecommendHolder() {
        runCatching {
            val clazz =
                "com.android.thememanager.recommend.view.listview.viewholder.LargeIconDetailRecommendViewHolder"
                    .toClass()
            clazz.declaredMethods.filter {
                it.parameterCount == 1 && it.parameterTypes[0] == Int::class.javaPrimitiveType
            }.forEach { method ->
                XposedBridge.hookMethod(method, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        param.args[0] = 0
                    }
                })
            }
        }.onFailure { Log.w(TAG, "[ThemeCompat] LargeIconRecommendHolder hook failed: $it") }
    }

    /** AdInfoResponse#isAdValid → false，广告数据一律视为无效。 */
    private fun hookAdInfoResponse() {
        runCatching {
            val clazz = "com.android.thememanager.basemodule.ad.model.AdInfoResponse".toClass()
            XposedBridge.hookAllMethods(clazz, "isAdValid", XC_MethodReplacement.returnConstant(false))
        }.onFailure { Log.w(TAG, "[ThemeCompat] isAdValid hook failed: $it") }
    }

    /** MODIFIED: 付费小组件入口开关 → false（主题商店进程内）。 */
    private fun hookMamlPaidWidget() {
        runCatching {
            val clazz = "com.miui.maml.widget.edit.MamlutilKt".toClass()
            XposedBridge.hookAllMethods(
                clazz, "themeManagerSupportPaidWidget", XC_MethodReplacement.returnConstant(false)
            )
        }.onFailure { Log.w(TAG, "[ThemeCompat] themeManagerSupportPaidWidget hook failed: $it") }
    }

    /**
     * 字体 / 铃声推广卡片 ViewHolder → 构造器 after 将 View 参数设为
     *  0x0 不可见（WhatIsThis 同款语义）。
     */
    private fun hideAdViewHolders() {
        listOf(
            "com.android.thememanager.recommend.view.listview.viewholder.SelfFontItemAdViewHolder",
            "com.android.thememanager.recommend.view.listview.viewholder.SelfRingtoneItemAdViewHolder",
        ).forEach { className ->
            runCatching {
                val clazz = className.toClass()
                clazz.declaredConstructors.forEach { ctor ->
                    XposedBridge.hookMethod(ctor, object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            param.args.filterIsInstance<View>().forEach { view ->
                                runCatching {
                                    view.layoutParams = FrameLayout.LayoutParams(0, 0)
                                    view.visibility = View.GONE
                                }
                            }
                        }
                    })
                }
            }.onFailure { Log.w(TAG, "[ThemeCompat] hide $className failed: $it") }
        }
    }
}
