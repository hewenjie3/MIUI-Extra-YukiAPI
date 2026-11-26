package moe.chenxy.miuiextra.hooker.theme

import android.content.Intent
import android.util.Log
import android.view.View
import moe.chenxy.miuiextra.xposed.Reflect
import moe.chenxy.miuiextra.xposed.XposedRuntime
import moe.chenxy.miuiextra.xposed.intercept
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
object ThemeManagerEnhanceHooker {

    private const val TAG = "Art_Chen"

    /** 价格语义方法名关键词：命中时只 hook 这些方法，避免按签名误伤无关方法 */
    private val PRICE_METHOD_KEYWORDS = arrayOf("price", "discount", "cost", "money")

    fun onHook() {
        // 远程配置未下发时按出厂默认（开启）安装，避免重装后首次开机不生效
        val themeCompat =
            XposedRuntime.prefBoolean("chen_main_settings", "theme_compatible_enabled", false)
        if (!themeCompat) return

        hookDrmService()
        hookOnlineResourceBought()
        hookLargeIconRightsFile()
        // 价格 / 推荐位：价格语义方法名优先、签名兜底，避免误伤同签名的无关方法
        hookPriceMethods(
            "com.android.thememanager.basemodule.views.DiscountPriceView", 2
        )
        hookPriceMethods(
            "com.android.thememanager.recommend.view.listview.viewholder.LargeIconDetailRecommendViewHolder", 1
        )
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
            val clazz = Reflect.loadClass("com.android.thememanager.controller.online.DrmService")
            Reflect.declaredMethods(clazz, "q")
                .filter { it.returnType.name.contains("DrmResult") }
                .forEach { method -> method.intercept { success } }
        }.onFailure { Log.w(TAG, "[ThemeCompat] DrmService#q hook failed: $it") }
    }

    /**
     * OnlineResourceDetail#toResource → after 将 bought 字段强制为 true。
     *  主题已全免费，标记为已购使商店允许直接应用（WhatIsThis 同款语义）。
     */
    private fun hookOnlineResourceBought() {
        runCatching {
            val clazz = Reflect.loadClass("com.android.thememanager.detail.theme.model.OnlineResourceDetail")
            Reflect.declaredMethods(clazz, "toResource").forEach { method ->
                method.intercept { chain ->
                    val result = chain.proceed()
                    val thisObject = chain.thisObject
                    if (thisObject != null) {
                        runCatching {
                            val field = thisObject.javaClass.getDeclaredField("bought")
                            field.isAccessible = true
                            field.set(thisObject, true)
                        }
                    }
                    result
                }
            }
        }.onFailure { Log.w(TAG, "[ThemeCompat] toResource hook failed: $it") }
    }

    /**
     * ThemeTaskReceiver#onReceive → 拦截框架 DRM 校验失败后派发的
     * CLEAR_THEME_RUNTIME_DATA 广播，跳过 RestoreDefault，避免自定义主题 /
     * 图标 / 字体 / 小组件在一段时间后被系统还原为默认配置。
     *
     * 该广播由 framework 的 miui.drm.ThemeReceiver#validateTheme 校验失败时发出，
     * 在 thememanager 进程内携带 drm_delete_path 触发 RestoreDefault#q。
     * 这里只拦截该 action，不影响正常的主题导入 / 删除流程。
     */
    private fun hookThemeTaskReceiver() {
        runCatching {
            val clazz = Reflect.loadClass("com.android.thememanager.service.ThemeTaskReceiver")
            Reflect.declaredMethods(clazz, "onReceive").forEach { method ->
                method.intercept { chain ->
                    val intent = chain.args.getOrNull(1) as? Intent
                    if (intent?.action == "miui.intent.action.CLEAR_THEME_RUNTIME_DATA") {
                        Log.w(
                            TAG,
                            "[ThemeCompat] block CLEAR_THEME_RUNTIME_DATA, skip RestoreDefault"
                        )
                        null
                    } else {
                        chain.proceed()
                    }
                }
            }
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
                Reflect.loadClass("com.android.thememanager.basemodule.resource.model.Resource")
            val taskClass = Reflect.loadClass("com.android.thememanager.util.ApplyLargeIconTask")
            val getProductId = resourceClass.getMethod("getProductId")
            taskClass.declaredConstructors.forEach { ctor ->
                ctor.isAccessible = true
                ctor.intercept { chain ->
                    val result = chain.proceed()
                    val thisObject = chain.thisObject ?: return@intercept result
                    runCatching {
                        // 优先从构造参数中取 Resource，兼容字段名混淆变化
                        val resource = chain.args.firstOrNull {
                            it != null && resourceClass.isInstance(it)
                        } ?: thisObject.javaClass.declaredFields
                            .firstOrNull { it.type == resourceClass }
                            ?.let { field ->
                                field.isAccessible = true
                                field.get(thisObject)
                            }
                            ?: return@runCatching
                        val productId = getProductId.invoke(resource) as? String
                        if (productId.isNullOrEmpty()) return@runCatching
                        val rightsDir = File(
                            "/storage/emulated/0/Android/data/com.android.thememanager" +
                                "/files/MIUI/theme/.data/rights/theme/"
                        )
                        if (!rightsDir.exists() && !rightsDir.mkdirs()) {
                            Log.w(TAG, "[ThemeCompat] create rights dir failed: $rightsDir")
                            return@runCatching
                        }
                        val rightsFile = File(rightsDir, "$productId-largeicons.mra")
                        if (!rightsFile.exists() && rightsFile.createNewFile()) {
                            Log.w(TAG, "[ThemeCompat] created largeicons rights file: $rightsFile")
                        }
                    }
                    result
                }
            }
        }.onFailure { Log.w(TAG, "[ThemeCompat] LargeIcon rights file hook failed: $it") }
    }

    /**
     * 将类中「价格相关」整数参数方法的全部参数改写为 0（隐藏划线价 / 推荐位价格）。
     *
     * 纯按参数签名批量 hook 会误伤同签名的无关方法（如绑定位置 position），
     * 因此优先匹配带价格语义的方法名；命名被混淆到无法识别时才退回签名匹配。
     *
     * @param className 目标类全名
     * @param paramCount 目标方法参数个数（参数类型均为 int）
     */
    private fun hookPriceMethods(className: String, paramCount: Int) {
        runCatching {
            val clazz = Reflect.loadClass(className)
            val bySignature = clazz.declaredMethods.filter { method ->
                method.parameterCount == paramCount &&
                    method.parameterTypes.all { it == Int::class.javaPrimitiveType }
            }
            if (bySignature.isEmpty()) return
            val byName = bySignature.filter { method ->
                val name = method.name.lowercase()
                PRICE_METHOD_KEYWORDS.any { name.contains(it) }
            }
            val targets = byName.ifEmpty { bySignature }
            // 打印实际命中，便于装机核对按名收窄后是否仍有遗漏
            Log.w(
                TAG,
                "[ThemeCompat] $className hooked: " +
                    targets.joinToString { "${it.name}/${it.parameterCount}" }
            )
            targets.forEach { method ->
                method.isAccessible = true
                method.intercept { chain -> chain.proceed(Array<Any?>(paramCount) { 0 }) }
            }
        }.onFailure { Log.w(TAG, "[ThemeCompat] hook price methods of $className failed: $it") }
    }

    /** AdInfoResponse#isAdValid → false，广告数据一律视为无效。 */
    private fun hookAdInfoResponse() {
        runCatching {
            val clazz = Reflect.loadClass("com.android.thememanager.basemodule.ad.model.AdInfoResponse")
            Reflect.declaredMethods(clazz, "isAdValid").forEach { method ->
                method.intercept { false }
            }
        }.onFailure { Log.w(TAG, "[ThemeCompat] isAdValid hook failed: $it") }
    }

    /** MODIFIED: 付费小组件入口开关 → false（主题商店进程内）。 */
    private fun hookMamlPaidWidget() {
        runCatching {
            val clazz = Reflect.loadClass("com.miui.maml.widget.edit.MamlutilKt")
            Reflect.declaredMethods(clazz, "themeManagerSupportPaidWidget").forEach { method ->
                method.intercept { false }
            }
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
                val clazz = Reflect.loadClass(className)
                clazz.declaredConstructors.forEach { ctor ->
                    ctor.isAccessible = true
                    ctor.intercept { chain ->
                        val result = chain.proceed()
                        chain.args.filterIsInstance<View>().forEach { view ->
                            // 只置 GONE：父容器类型未知，强设 FrameLayout.LayoutParams 会在布局期类型不匹配
                            runCatching { view.visibility = View.GONE }
                        }
                        result
                    }
                }
            }.onFailure { Log.w(TAG, "[ThemeCompat] hide $className failed: $it") }
        }
    }
}
