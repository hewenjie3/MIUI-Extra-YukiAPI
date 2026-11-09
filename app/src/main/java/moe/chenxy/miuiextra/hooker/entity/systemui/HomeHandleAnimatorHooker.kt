package moe.chenxy.miuiextra.hooker.entity.systemui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Insets
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Point
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.InputEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.graphics.blue
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.graphics.green
import androidx.core.graphics.red
import moe.chenxy.miuiextra.xposed.Reflect
import moe.chenxy.miuiextra.xposed.XposedRuntime
import moe.chenxy.miuiextra.xposed.intercept
import moe.chenxy.miuiextra.utils.PrefsLiveSync
import moe.chenxy.miuiextra.hooker.entity.systemui.MiBlurCompatUtils.clearMiBackgroundBlendColorCompat
import moe.chenxy.miuiextra.hooker.entity.systemui.MiBlurCompatUtils.getPassWindowBlurEnabled
import moe.chenxy.miuiextra.hooker.entity.systemui.MiBlurCompatUtils.isSupportMiBlur
import moe.chenxy.miuiextra.hooker.entity.systemui.MiBlurCompatUtils.setMiBackgroundBlurRadius
import moe.chenxy.miuiextra.hooker.entity.systemui.MiBlurCompatUtils.setMiGlassBlurRadiusCompat
import moe.chenxy.miuiextra.hooker.entity.systemui.MiBlurCompatUtils.setMiGlassCompat
import moe.chenxy.miuiextra.hooker.entity.systemui.MiBlurCompatUtils.setMiViewBlurModeCompat
import moe.chenxy.miuiextra.hooker.entity.systemui.MiBlurCompatUtils.setMiViewMaterialTypeCompat
import moe.chenxy.miuiextra.hooker.entity.systemui.MiBlurCompatUtils.setPassWindowBlurEnabledCompat
import moe.chenxy.miuiextra.utils.ChenUtils
import kotlin.math.abs
import kotlin.math.roundToInt


object HomeHandleAnimatorHooker {
    /** 沉浸模式下仍保留系统底部占位的应用白名单（逗号分隔，默认微信/抖音） */
    private const val LIFT_APPS_KEY = "chen_home_handle_lift_apps"
    private const val DEFAULT_LIFT_APPS = "com.tencent.mm,com.ss.android.ugc.aweme"

    /** libxposed 远程配置只读视图，框架实时同步 App 侧写入 */
    private class Prefs(private val group: String) {
        private val sp get() = XposedRuntime.remotePreferences(group)

        fun getBoolean(key: String, def: Boolean): Boolean = sp?.getBoolean(key, def) ?: def

        fun getInt(key: String, def: Int): Int = sp?.getInt(key, def) ?: def

        fun getString(key: String, def: String): String = sp?.getString(key, def) ?: def
    }

    private val mainPrefs = Prefs("chen_main_settings")

    // 系统 notification_glass_params_normal（42 项），柔光玻璃的标准参数
    private val GLASS_PARAMS = floatArrayOf(
        0.67f, 0.16f, 0.09f, 0f,
        0.24f, 1.4f, -0.02f, 0.30f,
        0.6f, 1.0f, 0.03f, 1.0f,
        1.0f, 1.0f, 0.10f, 0.2f,
        0.3f, 1.0f, 1.0f, 72.0f,
        3.8f, 80.0f, 800.0f, 1.2f,
        1.0f, -0.4f, 0.6f, -0.8f,
        1.4f, 0.7f, 0.8f, 1.15f,
        4.0f, 2.0f, 0f, 0f,
        0f, 0f, 0f, 0f,
        0f, 0f
    )
    private val EMPTY_GLASS_PARAMS = FloatArray(GLASS_PARAMS.size)

    // 玻璃色调预设（RGB，用于兼容旧版索引配置；新配置直接保存 ARGB 色值）
    private val GLASS_TINT_PRESETS = intArrayOf(
        0xFFFFFF, // 纯白
        0xBFD8FF, // 冷蓝
        0xBFF6F0, // 冰青
        0xFFE6BF, // 暖金
        0xE3C9FF, // 浅紫
    )

    private fun presetTintColor(index: Int): Int =
        (GLASS_TINT_PRESETS.getOrElse(index.coerceIn(0, GLASS_TINT_PRESETS.lastIndex)) {
            GLASS_TINT_PRESETS[0]
        }) or 0xFF000000.toInt()

    private fun blendColor(base: Int, overlay: Int, weight: Float): Int {
        val w = weight.coerceIn(0f, 1f)
        val r = (Color.red(base) * (1 - w) + Color.red(overlay) * w).toInt()
        val g = (Color.green(base) * (1 - w) + Color.green(overlay) * w).toInt()
        val b = (Color.blue(base) * (1 - w) + Color.blue(overlay) * w).toInt()
        return Color.argb(Color.alpha(base), r, g, b)
    }

    @Volatile
    var mIsInHome = false

    enum class EventType {
        NORMAL,
        HOME,
        PRESSED
    }

    data class HomeHandleSettings(
        val transDegree: Int,
        val scaleX: Float,
        val scaleY: Float,
        val offsetX: Float,
        val offsetY: Float,
        val alphaAnimDuration: Long,
        val scaleAnimDuration: Long,
        val xyAnimDuration: Long,
    )

    private lateinit var zoomXAnimator: ValueAnimator
    private lateinit var zoomYAnimator: ValueAnimator
    private lateinit var xAnimator: ValueAnimator
    private lateinit var yAnimator: ValueAnimator
    private lateinit var alphaAnimator: ValueAnimator

    private lateinit var normalSettings: HomeHandleSettings
    private lateinit var pressedSettings: HomeHandleSettings
    private lateinit var onHomeSettings: HomeHandleSettings

    @SuppressLint("DiscouragedApi")
    fun onHook() {
        val isAboveU = ChenUtils.isAboveAndroidVersion(ChenUtils.Companion.AndroidVersion.U)
        var mContext: Context? = null
        var mHandler: Handler? = null

        lateinit var mHomeHandle: View

        var mHomeHandleId: Int = -1
        var barHeight = 0
        var origBarHeight = 0
        var yOffset = 0f
        var orientation = 0
        var isHidden = false
        var lastIsHidden = false
        // 系统（MIUI HomeHandleVisibilityController）当前是否要求隐藏小白条。
        // MIUI 会独立把手势条视图 alpha 置 0 来隐藏（沉浸/锁屏等），模块必须跟随该状态，
        // 否则模块的透明度动画会覆盖系统的隐藏决策（全屏不自动隐藏），
        // 同时也不能再用 alpha==0 作为「不可交互」判据（会把正常点击丢弃）。
        var systemHandleHidden = false
        // 是否成功同步到系统的隐藏状态（HomeHandleVisibilityController hook 是否可用）。
        // false 时点击守卫回退到 alpha==0 判据，避免在其它 ROM 上把系统隐藏的小白条重新显示。
        var hideStateSynced = false
        var disableHomeHandleMovement = mainPrefs.getBoolean("home_handle_disable_move_event", false)
        // 「跟手」开关与跟手行程（像素），替代原先被夹在 ±36px 内、几乎无效的移动逻辑
        var followEnabled = mainPrefs.getBoolean("home_handle_follow_enabled", true)
        var followMaxVal = mainPrefs.getInt("home_handle_follow_max", 160).toFloat()

        // 柔光玻璃：开关 + 可 DIY 参数（均可在设置页调节，广播实时下发到本进程）
        var useGlass = mainPrefs.getBoolean("chen_home_handle_glass", false)
        // 药丸不透明度（0-100，越高越实、越低越通透）
        var glassFillAlpha = 20
        // 系统材质模糊半径（px，小/大）
        var glassBlurSmall = 18
        var glassBlurBig = 76
        // 棱边、斜向反光、顶部提亮、底部压暗强度（0-100）
        var glassEdgeStrength = 75
        var glassSheenStrength = 55
        var glassTopLight = 90
        var glassBottomDark = 30
        // 色调 ARGB（新配置）；旧配置为 0-4 预设索引
        var glassTintColor = presetTintColor(0)
        var glassApplied = false
        var homeHandleReady = false
        // MODIFIED: 记录系统最后一次写入 mPaint 的底色与透明度（未叠加模块色调）。
        //  原实现只在首次应用玻璃时缓存 origPaintColor，进入 App / 回到桌面后系统自适应色变化，
        //  仍按旧色混合，导致玻璃小白条压暗且在桌面上不恢复。
        var systemPaintColor = -1
        var systemPaintAlpha = -1
        // 参数变化标记：置 true 后 onDraw 下一帧重建渐变
        var glassDirty = false
        var glassLiveSyncRegistered = false
        // 设置页动画参数实时预览回调（在状态机函数定义完成后赋值）
        var animPreview: (() -> Unit)? = null
        val animPreviewPost = Runnable { animPreview?.invoke() }
        // 最近一次 setWindowState 回调的 NavigationBar 实例，用于纠偏时重新读取沉浸标志
        var navigationBarInstance: Any? = null
        // 输入监听/解锁广播只注册一次：导航栏可能构造多个 NavigationBarInflaterView，
        // 重复注册会让每个触摸事件被处理 3 次，引发透明度/缩放动画互相打断（偶发状态异常）。
        var inputListenerRegistered = false

        /** 从 libxposed 远程配置读取全部玻璃参数 */
        fun readGlassPrefs() {
            useGlass = mainPrefs.getBoolean("chen_home_handle_glass", false)
            glassFillAlpha = mainPrefs.getInt("chen_glass_fill_alpha", 20).coerceIn(0, 100)
            glassBlurSmall = mainPrefs.getInt("chen_glass_blur_small", 18).coerceIn(0, 60)
            glassBlurBig = mainPrefs.getInt("chen_glass_blur_big", 76).coerceIn(0, 240)
            glassEdgeStrength = mainPrefs.getInt("chen_glass_edge", 75).coerceIn(0, 100)
            glassSheenStrength = mainPrefs.getInt("chen_glass_sheen", 55).coerceIn(0, 100)
            glassTopLight = mainPrefs.getInt("chen_glass_top_light", 90).coerceIn(0, 100)
            glassBottomDark = mainPrefs.getInt("chen_glass_bottom_dark", 30).coerceIn(0, 100)
            val storedColor = mainPrefs.getInt("chen_glass_tint_color", Int.MIN_VALUE)
            glassTintColor = if (storedColor != Int.MIN_VALUE) {
                storedColor
            } else {
                presetTintColor(mainPrefs.getInt("chen_glass_tint", 0))
            }
        }

        /** 当前色调 RGB（不含 alpha） */
        fun tintRgb(): Int = glassTintColor and 0x00FFFFFF

        var topActivityObserver: Any? = null

        fun getSetting(type: EventType): HomeHandleSettings {
            return HomeHandleSettings(
                mainPrefs.getInt("home_handle_setting_transdegree_${type.name.lowercase()}", 30),
                mainPrefs.getInt("home_handle_setting_scalex_${type.name.lowercase()}", 100)
                    .toFloat() / 100,
                mainPrefs.getInt("home_handle_setting_scaley_${type.name.lowercase()}", 100)
                    .toFloat() / 100,
                mainPrefs.getInt("home_handle_setting_offsetx_${type.name.lowercase()}", 0)
                    .toFloat(),
                mainPrefs.getInt("home_handle_setting_offsety_${type.name.lowercase()}", 0)
                    .toFloat(),
                mainPrefs.getInt("home_handle_setting_duration_alpha_${type.name.lowercase()}", 600).toLong(),
                mainPrefs.getInt("home_handle_setting_duration_scale_${type.name.lowercase()}", 600).toLong(),
                mainPrefs.getInt("home_handle_setting_duration_xy_${type.name.lowercase()}", 600).toLong(),
            )
        }

        /**
         * 解析占位白名单配置（逗号分隔的包名）。
         */
        fun parseLiftApps(raw: String?): Set<String> =
            raw?.split(',')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?.toSet()
                ?: emptySet()

        /** 沉浸模式下保留系统底部占位的应用白名单（默认微信/抖音） */
        var liftApps: Set<String> =
            parseLiftApps(mainPrefs.getString(LIFT_APPS_KEY, DEFAULT_LIFT_APPS))

        /** 当前顶部应用包名（由顶部 Activity 监听维护），用于匹配占位白名单 */
        var currentTopPackage: String? = null

        /**
         * 读取当前顶部应用包名。
         * 优先同步读取 MIUI 顶部 Activity 观察器的内存字段（纯反射读字段，无 Binder 开销），
         * 保证应用第一帧布局时就能拿到正确包名，避免先按沉浸布局、下一帧再跳占位的二次变化。
         */
        fun resolveTopPackage(): String? {
            topActivityObserver?.let { observer ->
                val latest = queryTopActivity(observer)?.packageName
                if (latest != null && latest != currentTopPackage) {
                    currentTopPackage = latest
                }
            }
            return currentTopPackage
        }

        /**
         * 应用/清除小白条的柔光玻璃材质。
         * 调用序列与系统 ModalMiPlayGlassEffect 保持一致。
         */
        fun applyGlassStyle() {
            if (!homeHandleReady) return
            runCatching {
                if (useGlass) {
                    if (glassApplied) return
                    val small = glassBlurSmall.coerceIn(0, 60)
                    val big = glassBlurBig.coerceIn(0, 240)
                    mHomeHandle.setMiViewBlurModeCompat(1)
                    mHomeHandle.setMiGlassBlurRadiusCompat(small, big)
                    mHomeHandle.setMiViewMaterialTypeCompat(1)
                    mHomeHandle.setMiGlassCompat(GLASS_PARAMS)
                    // 自适应半透明玻璃：沿用系统根据当前底色算出的颜色，只压低不透明度。
                    // MODIFIED: 每次应用都重新记录系统当前自适应底色，避免沿用启动时的旧色。
                    val paint = Reflect.getObjectField(mHomeHandle, "mPaint") as? Paint
                    if (paint != null) {
                        systemPaintColor = paint.color
                        systemPaintAlpha = paint.alpha
                        // 在系统自适应底色上叠加用户色调，保留明暗适应的同时让颜色可感知
                        paint.color = blendColor(systemPaintColor, glassTintColor, 0.45f)
                        paint.alpha = glassFillAlpha * 255 / 100
                    }
                    glassDirty = true
                    glassApplied = true
                    runCatching { mHomeHandle.invalidate() }
                    Log.w(
                        "Art_Chen",
                        "[HH] glass applied small=$small big=$big fillAlpha=$glassFillAlpha " +
                            "edge=$glassEdgeStrength sheen=$glassSheenStrength top=$glassTopLight " +
                            "bottom=$glassBottomDark tint=#${Integer.toHexString(glassTintColor)} " +
                            "size=${mHomeHandle.width}x${mHomeHandle.height}"
                    )
                } else if (glassApplied) {
                    mHomeHandle.setMiViewBlurModeCompat(0)
                    mHomeHandle.clearMiBackgroundBlendColorCompat()
                    mHomeHandle.setMiGlassCompat(EMPTY_GLASS_PARAMS)
                    mHomeHandle.setMiViewMaterialTypeCompat(0)
                    val paint = Reflect.getObjectField(mHomeHandle, "mPaint") as? Paint
                    if (paint != null) {
                        if (systemPaintColor >= 0) paint.color = systemPaintColor
                        if (systemPaintAlpha >= 0) paint.alpha = systemPaintAlpha
                    }
                    glassApplied = false
                    Log.w("Art_Chen", "[HH] glass material cleared")
                }
            }.onFailure { Log.w("Art_Chen", "[HH] applyGlassStyle failed: $it") }
        }

        /**
         * 记录系统刚写入的自适应底色。
         * 只能在系统 setDarkIntensity 执行完之后调用，否则会把模块叠加过色调的颜色
         * 误当成系统底色，反复混合导致颜色漂移。
         */
        fun captureSystemPaintBase() {
            if (!homeHandleReady) return
            runCatching {
                val paint = Reflect.getObjectField(mHomeHandle, "mPaint") as? Paint ?: return
                systemPaintColor = paint.color
                systemPaintAlpha = paint.alpha
            }.onFailure { Log.w("Art_Chen", "[HH] captureSystemPaintBase failed: $it") }
        }

        /** 在已记录的系统底色上叠加模块色调/透明度。 */
        fun applyGlassPaintTint() {
            if (!homeHandleReady || !glassApplied || systemPaintColor < 0) return
            runCatching {
                val paint = Reflect.getObjectField(mHomeHandle, "mPaint") as? Paint ?: return
                paint.color = blendColor(systemPaintColor, glassTintColor, 0.45f)
                paint.alpha = glassFillAlpha * 255 / 100
                glassDirty = true
            }.onFailure { Log.w("Art_Chen", "[HH] applyGlassPaintTint failed: $it") }
        }

        /**
         * 强制刷新背景模糊采样。
         *
         * 仅重复下发相同材质参数时，系统会判定“状态未变化”而跳过重建模糊层，
         * 表现为 App / 桌面切换后玻璃条仍采样上一屏内容（压暗、模糊），
         * 直到下滑控制中心让小白条隐藏再显示才恢复。
         * 这里先关闭模糊、下一帧再开启，强制系统重建模糊层并重新采样。
         */
        fun refreshGlassBackdrop() {
            if (!homeHandleReady || !glassApplied) return
            runCatching {
                mHomeHandle.setMiViewBlurModeCompat(0)
                mHomeHandle.setMiGlassBlurRadiusCompat(glassBlurSmall, glassBlurBig)
                mHomeHandle.setMiGlassCompat(GLASS_PARAMS)
                mHomeHandle.setMiViewMaterialTypeCompat(1)
                runCatching { mHomeHandle.invalidate() }
                mHandler?.postDelayed({
                    if (!glassApplied) return@postDelayed
                    runCatching {
                        mHomeHandle.setMiViewBlurModeCompat(1)
                        mHomeHandle.setMiGlassBlurRadiusCompat(glassBlurSmall, glassBlurBig)
                        mHomeHandle.setMiGlassCompat(GLASS_PARAMS)
                        mHomeHandle.setMiViewMaterialTypeCompat(1)
                        applyGlassPaintTint()
                        glassDirty = true
                        runCatching { mHomeHandle.invalidate() }
                    }.onFailure { Log.w("Art_Chen", "[HH] refreshGlassBackdrop(enable) failed: $it") }
                }, 32)
            }.onFailure { Log.w("Art_Chen", "[HH] refreshGlassBackdrop failed: $it") }
        }

        /** 在窗口切换动画/壁纸重绘完成后延时刷新玻璃背景。 */
        fun scheduleGlassRefresh() {
            if (!useGlass) return
            mHandler?.postDelayed({ refreshGlassBackdrop() }, 80)
            mHandler?.postDelayed({ refreshGlassBackdrop() }, 420)
        }

        /** 请求导航栏重新布局，重新计算窗口高度与底部 inset。 */
        fun requestNavBarReposition() {
            navigationBarInstance?.let { bar ->
                runCatching { Reflect.callMethod(bar, "repositionNavigationBar", orientation) }
                    .onFailure { Log.w("Art_Chen", "[HH] repositionNavigationBar failed: $it") }
            }
        }

        /**
         * 垂直偏移/跟手行程变化后，主动触发一次导航栏重新布局，
         * 让 getBarLayoutParamsForRotation 重新计算窗口高度：
         * 负向偏移增大时及时扩高避免裁剪，恢复/减小时及时缩回。
         */
        fun ensureNavBarVerticalSpace() {
            if (origBarHeight <= 0) return
            var needed = 0
            EventType.values().forEach { t ->
                val offset = mainPrefs.getInt("home_handle_setting_offsety_${t.name.lowercase()}", 0)
                if (-offset > needed) needed = -offset
            }
            val isTurboNow = mainPrefs.getBoolean("chen_home_handle_anim_turbo_mode", false)
            val followEnabledNow = mainPrefs.getBoolean("home_handle_follow_enabled", true)
            val followMaxNow = mainPrefs.getInt("home_handle_follow_max", 160)
            val baseExtra = when {
                isTurboNow && followEnabledNow -> maxOf(origBarHeight, followMaxNow)
                isTurboNow -> origBarHeight
                followEnabledNow -> followMaxNow
                else -> 0
            }
            val desiredExtra = maxOf(baseExtra, needed)
            if (desiredExtra == barHeight - origBarHeight) return
            requestNavBarReposition()
        }

        val repositionPost = Runnable { ensureNavBarVerticalSpace() }

        // 沉浸模式/占位白名单/应用切换/隐藏状态变化时，重排导航栏以立即更新应用底部 inset
        val immersiveInsetPost = Runnable { requestNavBarReposition() }

        /**
         * 应用/桌面切换时立即下发 inset，避免异步 post 晚于应用首帧，
         * 导致应用先按旧 inset 画一帧、下一帧再跳 60px（用户可见的闪烁）。
         * 先走最轻的 updateViewLayout，下一帧再做完整重排收敛按钮与小白条状态。
         */
        fun applyInsetImmediately() {
            navigationBarInstance?.let { bar ->
                runCatching { Reflect.callMethod(bar, "updateViewLayout", orientation) }
                    .onFailure { requestNavBarReposition() }
            }
            mHandler?.removeCallbacks(immersiveInsetPost)
            mHandler?.post(immersiveInsetPost)
        }

        /**
         * 注册配置实时同步接收器：设置页拖动滑杆后立即刷新玻璃观感（零延迟，无需重启 SystemUI）。
         */
        fun registerGlassLiveSync(ctx: Context) {
            if (glassLiveSyncRegistered) return
            runCatching {
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(context: Context?, intent: Intent?) {
                        if (intent?.getStringExtra(PrefsLiveSync.EXTRA_PREFS_NAME) != "chen_main_settings") return
                        @Suppress("UNCHECKED_CAST")
                        val map = intent.getSerializableExtra(PrefsLiveSync.EXTRA_PREFS_MAP)
                            as? Map<String, String> ?: return
                        useGlass = PrefsLiveSync.decodeBoolean(
                            map["chen_home_handle_glass"], useGlass
                        )
                        glassFillAlpha = PrefsLiveSync.decodeInt(
                            map["chen_glass_fill_alpha"], glassFillAlpha
                        ).coerceIn(0, 100)
                        glassBlurSmall = PrefsLiveSync.decodeInt(
                            map["chen_glass_blur_small"], glassBlurSmall
                        ).coerceIn(0, 60)
                        glassBlurBig = PrefsLiveSync.decodeInt(
                            map["chen_glass_blur_big"], glassBlurBig
                        ).coerceIn(0, 240)
                        glassEdgeStrength = PrefsLiveSync.decodeInt(
                            map["chen_glass_edge"], glassEdgeStrength
                        ).coerceIn(0, 100)
                        glassSheenStrength = PrefsLiveSync.decodeInt(
                            map["chen_glass_sheen"], glassSheenStrength
                        ).coerceIn(0, 100)
                        glassTopLight = PrefsLiveSync.decodeInt(
                            map["chen_glass_top_light"], glassTopLight
                        ).coerceIn(0, 100)
                        glassBottomDark = PrefsLiveSync.decodeInt(
                            map["chen_glass_bottom_dark"], glassBottomDark
                        ).coerceIn(0, 100)
                        val storedColor = PrefsLiveSync.decodeInt(
                            map["chen_glass_tint_color"], Int.MIN_VALUE
                        )
                        glassTintColor = if (storedColor != Int.MIN_VALUE) {
                            storedColor
                        } else {
                            presetTintColor(
                                PrefsLiveSync.decodeInt(map["chen_glass_tint"], 0)
                            )
                        }
                        // 强制重建渐变并重新下发材质参数；
                        // 仅在开启状态下重置 glassApplied 以触发重设，关闭时保留以便走清理分支。
                        glassDirty = true
                        // MODIFIED: 只有玻璃相关参数变化时才重新下发材质，
                        //  避免调整动画参数时反复重建玻璃导致短暂闪烁/消失。
                        val glassChanged = map.keys.any {
                            it == "chen_home_handle_glass" || it.startsWith("chen_glass_")
                        }
                        if (glassChanged) {
                            if (useGlass) glassApplied = false
                            applyGlassStyle()
                        }
                        if (homeHandleReady) {
                            runCatching { mHomeHandle.invalidate() }
                        }
                        // MODIFIED: 占位白名单 / 沉浸开关变化后实时更新，无需重启 SystemUI
                        map[LIFT_APPS_KEY]?.let { raw ->
                            if (raw.startsWith("s:")) {
                                liftApps = parseLiftApps(raw.substring(2))
                            }
                        }
                        if (map.containsKey("chen_home_handle_no_space")) {
                            mHandler?.removeCallbacks(immersiveInsetPost)
                            mHandler?.post(immersiveInsetPost)
                        }
                        // MODIFIED: 动画参数实时预览。设置页修改缩放/偏移/时长后立即按当前状态重放，
                        //  避免「参数改了没反应」以及偶发残留隐藏状态。
                        if (map.keys.any {
                                it.startsWith("home_handle_setting_") ||
                                    it == "home_handle_follow_enabled" ||
                                    it == "home_handle_follow_max"
                            }
                        ) {
                            // 垂直偏移可能需要更大的向上窗口空间，先重排导航栏再预览
                            if (map.keys.any {
                                    it.startsWith("home_handle_setting_offsety_") ||
                                        it == "home_handle_follow_enabled" ||
                                        it == "home_handle_follow_max"
                                }
                            ) {
                                mHandler?.removeCallbacks(repositionPost)
                                mHandler?.postDelayed(repositionPost, 120)
                            }
                            mHandler?.removeCallbacks(animPreviewPost)
                            mHandler?.postDelayed(animPreviewPost, 120)
                        }
                    }
                }
                val filter = IntentFilter(PrefsLiveSync.ACTION_PREFS_CHANGED)
                val scheduler = Handler(Looper.getMainLooper())
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    ctx.registerReceiver(
                        receiver, filter, PrefsLiveSync.PREFS_SYNC_PERMISSION, scheduler,
                        Context.RECEIVER_EXPORTED
                    )
                } else {
                    ctx.registerReceiver(receiver, filter, PrefsLiveSync.PREFS_SYNC_PERMISSION, scheduler)
                }
                glassLiveSyncRegistered = true
            }.onFailure { Log.w("Art_Chen", "[HH] register glass live sync failed: $it") }
        }

        fun updateSettings() {
            // 远程配置由框架实时同步，每次调用都读取最新值
            normalSettings = getSetting(EventType.NORMAL)
            pressedSettings = getSetting(EventType.PRESSED)
            onHomeSettings = getSetting(EventType.HOME)

            disableHomeHandleMovement = mainPrefs.getBoolean("home_handle_disable_move_event", false)
            followEnabled = mainPrefs.getBoolean("home_handle_follow_enabled", true)
            followMaxVal = mainPrefs.getInt("home_handle_follow_max", 160).toFloat()
            readGlassPrefs()
            glassDirty = true
            applyGlassStyle()
        }

        /**
         * 药丸在 View 坐标系中的纵向中心。
         * 系统 NavigationHandle 的绘制公式为 height - mBottom - mRadius，
         * 读取失败时退回 View 高度中点。
         */
        fun pillCenterY(): Float {
            val height = mHomeHandle.height.toFloat()
            if (height <= 0f) return 0f
            val bottom = runCatching { Reflect.getFloatField(mHomeHandle, "mBottom") }
                .getOrDefault(0f)
            val radius = runCatching { Reflect.getFloatField(mHomeHandle, "mRadius") }
                .getOrDefault(0f)
            val center = height - bottom - radius
            return if (center.isFinite() && center > 0f) center else height / 2f
        }

        fun animateZoomTo(scaleX: Float, scaleY: Float, duration: Long) {
            if (!this::zoomXAnimator.isInitialized) {
                zoomXAnimator = ValueAnimator()
                zoomYAnimator = ValueAnimator()
                zoomXAnimator.interpolator = PathInterpolator(0.39f, 1.58f, 0.44f, 1.07f)
                zoomYAnimator.interpolator = PathInterpolator(0.39f, 1.58f, 0.44f, 1.07f)

                zoomXAnimator.addUpdateListener {
                    mHomeHandle.scaleX = it.animatedValue as Float
                }
                zoomYAnimator.addUpdateListener {
                    mHomeHandle.scaleY = it.animatedValue as Float
                }
            }

            mHomeHandle.pivotX = (mHomeHandle.width / 2).toFloat()
            // MODIFIED: 缩放中心统一固定到药丸自身中心（Turbo / 非 Turbo 一致）。
            //  原实现非 Turbo 不设置 pivotY、Turbo 用 origBarHeight*1.5，
            //  两者都依赖会随跟手行程扩展的窗口高度，药丸不在缩放中心上，
            //  修改缩放 Y 时会连带上下位移（“一改缩放就往下移”）。
            mHomeHandle.pivotY = pillCenterY()
            if (zoomXAnimator.isRunning) zoomXAnimator.cancel()
            if (zoomYAnimator.isRunning) zoomYAnimator.cancel()

            zoomXAnimator.setFloatValues(mHomeHandle.scaleX, scaleX)
            zoomYAnimator.setFloatValues(mHomeHandle.scaleY, scaleY)
            zoomXAnimator.duration = duration
            zoomYAnimator.duration = duration

            zoomXAnimator.start()
            zoomYAnimator.start()
        }

        fun animateHomeHandleX(duration: Long, offset: Float) {
            if (!this::xAnimator.isInitialized) {
                xAnimator = ValueAnimator()
            }
            // Turbo 模式使用更强弹性插值器，松手回落带明显回弹
            xAnimator.interpolator =
                if (mainPrefs.getBoolean("chen_home_handle_anim_turbo_mode", false))
                    PathInterpolator(0.34f, 1.88f, 0.64f, 1f)
                else
                    PathInterpolator(0.39f, 1.58f, 0.44f, 1.07f)
            xAnimator.duration = duration
            xAnimator.setFloatValues(mHomeHandle.translationX, offset)

            xAnimator.addUpdateListener {
                mHomeHandle.translationX = it.animatedValue as Float
            }
            xAnimator.start()
        }

        fun animateHomeHandleY(duration: Long, offset: Float) {
            if (!this::yAnimator.isInitialized) {
                yAnimator = ValueAnimator()
                yAnimator.addUpdateListener {
                    mHomeHandle.translationY = it.animatedValue as Float
                }
            }
            // MODIFIED: Turbo 模式使用更强弹性插值器，松手回落带明显回弹（bouncy）
            yAnimator.interpolator =
                if (mainPrefs.getBoolean("chen_home_handle_anim_turbo_mode", false))
                    PathInterpolator(0.34f, 1.88f, 0.64f, 1f)
                else
                    PathInterpolator(0.39f, 1.58f, 0.44f, 1.07f)
            yAnimator.duration = duration
            yAnimator.setFloatValues(mHomeHandle.translationY, offset)

            yAnimator.start()
        }

        fun cancelHomeHandleXYAnim() {
            xAnimator.cancel()
            yAnimator.cancel()
        }

        fun animateHomeHandleXYToNormal(type: EventType) {
            val setting = when (type) {
                EventType.NORMAL -> normalSettings
                EventType.HOME -> onHomeSettings
                EventType.PRESSED -> pressedSettings
            }
            yOffset = setting.offsetY
            animateHomeHandleX(setting.xyAnimDuration, setting.offsetX)
            animateHomeHandleY(setting.xyAnimDuration, setting.offsetY)
        }

        val opacityHomeHandleRunnable = Runnable {
            if (alphaAnimator.isRunning) {
                alphaAnimator.cancel()
            }
            alphaAnimator.start()
        }

        val doOnOpacityUpdate = ValueAnimator.AnimatorUpdateListener {
            // Adjust alpha when doing anim
            mHomeHandle.alpha = it.animatedValue as Float
        }

        fun opacityHomeHandle(type: EventType) {
            var notStart = false
            updateSettings()

            // MODIFIED: 系统要求隐藏、或模块自身处于沉浸隐藏(isHidden)时，不执行透明度动画（保持隐藏），
            //  避免全屏/沉浸/锁屏场景把已隐藏的小白条重新显示出来（全屏不自动隐藏问题）。
            if (systemHandleHidden || isHidden) {
                if (this::alphaAnimator.isInitialized && alphaAnimator.isRunning) alphaAnimator.cancel()
                mHomeHandle.alpha = 0f
                return
            }

            if (!this::alphaAnimator.isInitialized) {
                alphaAnimator = ValueAnimator()
                alphaAnimator.addUpdateListener(doOnOpacityUpdate)
            }

            // 直接 cancel 当前动画后按目标状态执行，保证松手回落一定发生
            // （避免动画进行中 doOnEnd 递归续接丢失导致 PRESSED 卡死）
            if (alphaAnimator.isRunning) {
                alphaAnimator.cancel()
            }

            val duration =
                when {
                    type == EventType.HOME
                        // Normal or Press to Home
                    -> onHomeSettings.alphaAnimDuration

                    type == EventType.NORMAL && mHomeHandle.alpha != 0f
                        // Pressed to Normal
                    -> normalSettings.alphaAnimDuration * 2

                    type == EventType.NORMAL
                        // Home to Normal
                    -> normalSettings.alphaAnimDuration

                    else
                        // Normal to Press
                    -> pressedSettings.alphaAnimDuration
                }

            // MODIFIED: 不再改写系统 NavigationHandle 的 mDarkColor/mLightColor。
            //  系统 setDarkIntensity 会用这两个颜色做明暗自适应插值，模块强行改写会让
            //  进入 App / 回到桌面后的自适应色错乱（压暗不恢复）。颜色统一在
            //  setDarkIntensity hook 的 applyGlassPaintTint() 中处理。
            // 清理旧版本「小白条背景模糊」可能残留的 pass-window blur 状态
            if (mHomeHandle.isSupportMiBlur() && mHomeHandle.getPassWindowBlurEnabled()) {
                mHomeHandle.setMiBackgroundBlurRadius(0)
                mHomeHandle.setPassWindowBlurEnabledCompat(false)
            }

            // Normal alpha
            val to = when (type) {
                EventType.HOME -> 1 - (onHomeSettings.transDegree.toFloat() / 100)
                EventType.NORMAL -> 1 - (normalSettings.transDegree.toFloat() / 100)
                else -> 1 - (pressedSettings.transDegree.toFloat() / 100)
            }
            if (mHomeHandle.alpha == to) notStart = true
            alphaAnimator.setFloatValues(
                mHomeHandle.alpha,
                to
            )
            alphaAnimator.duration = duration

            if (!notStart) {
                mHandler?.removeCallbacks(opacityHomeHandleRunnable)
                mHandler?.post(opacityHomeHandleRunnable)
            }

            when (type) {
                EventType.NORMAL -> animateZoomTo(normalSettings.scaleX,
                    normalSettings.scaleY,
                    normalSettings.scaleAnimDuration)
                EventType.HOME -> animateZoomTo(onHomeSettings.scaleX, onHomeSettings.scaleY, onHomeSettings.scaleAnimDuration)
                else -> {
                    // MODIFIED: Turbo 按压时纵向压扁至 70%，配合 pivotY=origBarHeight*1.5
                    //  呈现「按进屏幕底部」的果冻感；松手回落 NORMAL/HOME 时自动恢复原设置值
                    val squash = if (mainPrefs.getBoolean("chen_home_handle_anim_turbo_mode", false)) 0.7f else 1f
                    animateZoomTo(pressedSettings.scaleX, pressedSettings.scaleY * squash, pressedSettings.scaleAnimDuration)
                }
            }
        }
        var motionTriggered = false

        /**
         * 读取系统 HomeHandleVisibilityController 的权威隐藏状态。
         * hook 偶发丢失/延迟时，模块缓存的 systemHandleHidden 会卡住，导致小白条永久不可见。
         * 读取失败返回 null（保持现有状态）。
         */
        fun readSystemHandleHidden(): Boolean? = runCatching {
            val clazz = Reflect.loadClassOrNull(
                "com.android.systemui.navigationbar.HomeHandleVisibilityController"
            ) ?: return null
            val instance = Reflect.getStaticObjectField(clazz, "instance") ?: return null
            Reflect.getBooleanField(instance, "isHidden")
        }.getOrNull()

        /**
         * 状态纠偏：App/桌面切换、系统隐藏动画竞态后，确保「应显示时一定显示」。
         *
         * 覆盖的偶发问题：
         * 1. 系统 alpha 隐藏动画晚于模块显示动画执行，最终 alpha 停在 0（小白条消失）；
         * 2. enterHome 因 motionTriggered 残留被跳过，回到桌面后仍停留在 NORMAL 参数；
         * 3. 离开全屏后 setWindowState 未回调，isHidden 永久为 true。
         */
        val reconcileRunnable = Runnable {
            if (!homeHandleReady) return@Runnable
            runCatching {
                readSystemHandleHidden()?.let {
                    systemHandleHidden = it
                    hideStateSynced = true
                }
                // 重新读取沉浸标志，避免离开全屏时 setWindowState 未回调导致永久隐藏
                navigationBarInstance?.let { bar ->
                    isHidden = runCatching {
                        Reflect.getBooleanField(bar, "mShowOrientedHandleForImmersiveMode")
                    }.getOrDefault(isHidden)
                }
                if (systemHandleHidden || isHidden || motionTriggered) return@Runnable
                val type = if (mIsInHome) EventType.HOME else EventType.NORMAL
                val target = 1 - getSetting(type).transDegree / 100f
                if (target > 0.01f && mHomeHandle.alpha < 0.05f) {
                    Log.w("Art_Chen", "[HH] reconcile: alpha=${mHomeHandle.alpha} -> $target ($type)")
                    scheduleGlassRefresh()
                }
                // 幂等重放当前状态：修复状态参数未切换、alpha 被系统动画覆盖等问题
                opacityHomeHandle(type)
                animateHomeHandleXYToNormal(type)
            }.onFailure { Log.w("Art_Chen", "[HH] reconcile failed: $it") }
        }

        /** 延时纠偏，覆盖切换动画结束后系统再次写入 alpha 的时间点。 */
        fun scheduleReconcile(delayMs: Long = 400) {
            mHandler?.postDelayed(reconcileRunnable, delayMs)
        }

        // CANCEL(pilfer) 后等待 relay 通道 UP 的超时兜底，
        // 防止 relay 链路异常导致手势条永久卡在 PRESSED 态
        val pilferFallbackRunnable = Runnable {
            if (motionTriggered) {
                Log.w("Art_Chen", "[HH] relay UP timeout, fallback release")
                val eventType = if (!mIsInHome) EventType.NORMAL else EventType.HOME
                opacityHomeHandle(eventType)
                animateHomeHandleXYToNormal(eventType)
                motionTriggered = false
            }
        }

        fun releaseGesture() {
            mHandler?.removeCallbacks(pilferFallbackRunnable)
            val eventType = if (!mIsInHome) EventType.NORMAL else EventType.HOME
            Log.w("Art_Chen", "[HH] release -> $eventType")
            opacityHomeHandle(eventType)
            animateHomeHandleXYToNormal(eventType)
            motionTriggered = false
        }

        fun leaveHome() {
            Log.w("Art_Chen", "[HH] leaveHome -> NORMAL")
            opacityHomeHandle(EventType.NORMAL)
            animateHomeHandleXYToNormal(EventType.NORMAL)
            // App/桌面切换后强制刷新玻璃背景，避免残留上一屏模糊内容
            scheduleGlassRefresh()
            scheduleReconcile(400)
            scheduleReconcile(1200)
            // MODIFIED: 同步下发 inset，确保应用首帧就按目标占位布局，避免先沉浸再抬高的闪烁
            applyInsetImmediately()
        }
        fun enterHome() {
            // Opacity after current motion released
            Log.w("Art_Chen", "[HH] enterHome motionTriggered=$motionTriggered -> HOME")
            if (!motionTriggered) {
                opacityHomeHandle(EventType.HOME)
                animateHomeHandleXYToNormal(EventType.HOME)
            }
            // 即使本次因跟手动作跳过状态切换，也在动画结束后纠偏并刷新玻璃背景
            scheduleGlassRefresh()
            scheduleReconcile(400)
            scheduleReconcile(1200)
            // MODIFIED: 同步下发 inset，回桌面时同样不留旧占位的一帧
            applyInsetImmediately()
        }

        // 设置页动画参数实时预览：按当前所处状态（应用内/桌面）立即重放一次
        animPreview = {
            if (homeHandleReady) {
                val type = if (mIsInHome) EventType.HOME else EventType.NORMAL
                opacityHomeHandle(type)
                animateHomeHandleXYToNormal(type)
            }
        }

        var baseX = -1f
        var baseY = -1f

        val isBoostMode = mainPrefs.getBoolean("chen_home_handle_anim_turbo_mode", false)
        // Cache Screen Height. IPC is expensive
        var screenRealHeight: Int
        var screenHeight: Int
        fun onInputEvent(inputEvent: InputEvent) {
            if (inputEvent is MotionEvent) {
                // obtain the event to local runnable to fix the race condition
                val motionEvent = MotionEvent.obtain(inputEvent)
//                        Log.i(
//                            "Art_Chen",
//                            "motionEvent actionMasked: ${motionEvent.actionMasked} x: ${motionEvent.x}, y: ${motionEvent.y}"
//                        )
                mHandler?.post {
                    if (motionEvent.actionMasked != MotionEvent.ACTION_MOVE) {
                        Log.w("Art_Chen", "[HH] evt action=${motionEvent.actionMasked} y=${motionEvent.y} mIsInHome=$mIsInHome")
                    }
                    if (motionEvent.actionMasked == MotionEvent.ACTION_DOWN
                        && (systemHandleHidden || isHidden
                                // 未同步到系统隐藏状态时（hook 不可用）回退到 alpha 判据
                                || (!hideStateSynced && mHomeHandle.alpha == 0f)
                                || mHomeHandle.scaleX <= 0f || mHomeHandle.scaleY <= 0f
                                || mHomeHandle.windowVisibility != View.VISIBLE)) {
                        // drop if the handle is hidden by the system (immersive/keyguard) or by user settings,
                        // or the handle is not laid out yet.
                        // MODIFIED: 不再仅用 mHomeHandle.alpha == 0f 判定——该 alpha 由 MIUI
                        //  HomeHandleVisibilityController 与模块共同写入，会误把正常点击丢弃
                        //  （表现为「点击小白条无响应」）；仅在本模块未能同步系统状态时回退用它。
                        return@post
                    }

                    if (disableHomeHandleMovement && motionEvent.actionMasked == MotionEvent.ACTION_MOVE) {
                        // drop if disable home handle movement
                        return@post
                    }

                    screenRealHeight = getScreenRealHeight(mContext!!)
                    screenHeight = getScreenHeight(mContext!!)
                    // onInputEvent will be done if mHandler post, so the original motionEvent will be recycled,
                    // so that we use the copy of event and recycle by ourself
                    val isNavigationBarArea: Boolean =
                        if (!isAboveU && screenRealHeight - screenHeight > 1) {
                            motionEvent.y > screenHeight
                        } else {
                            // on U, look like the real height - orig bar height is better

                            // Remove useless logs
//                                if (!isAboveU) {
//                                    Log.v(
//                                        "Art_Chen",
//                                        "Screen Height incorrect to calculate nav bar height, using fallback, value: ${
//                                            screenRealHeight - origBarHeight
//                                        }"
//                                    )
//                                }
                            // MODIFIED: 触发区由 origBarHeight 扩大一倍——原 60px 过窄，
                            //  手指按在小白条偏上位置时 DOWN 被丢弃导致完全不跟手
                            motionEvent.y > screenRealHeight - origBarHeight * 2
                        }

                    if (isNavigationBarArea) {
                        if (motionEvent.actionMasked == MotionEvent.ACTION_DOWN) {
                            if (!mIsInHome || mHomeHandle.alpha != 0f) {
                                opacityHomeHandle(EventType.PRESSED)
                                animateHomeHandleXYToNormal(EventType.PRESSED)
                            }
                            baseX = motionEvent.x
                            baseY = motionEvent.y
                            motionTriggered = true
                            Log.w("Art_Chen", "[HH] DOWN mIsInHome=$mIsInHome alpha=${runCatching { mHomeHandle.alpha }.getOrNull()}")
                        }
                    }

                    // 跟手闭环：DOWN -> PRESSED；MOVE -> 按开关跟随手指（行程 followMaxVal）；UP -> 回落基准态
                    if (motionEvent.actionMasked == MotionEvent.ACTION_MOVE && motionTriggered) {
                        cancelHomeHandleXYAnim()
                        // relay 接管期间 MOVE 流仍在持续时刷新兜底定时器，
                        // 避免慢速滑动（>600ms 无 UP）被误判为 relay 失联而提前回落
                        mHandler?.removeCallbacks(pilferFallbackRunnable)
                        mHandler?.postDelayed(pilferFallbackRunnable, 600)
                        if (followEnabled && orientation == 0) {
                            // Turbo 跟手系数 1.0（1:1 完全跟手），普通模式 0.45
                            val factorY = if (isBoostMode) 1.0f else 0.45f
                            val factorX = 0.45f
                            // MODIFIED: 行程上限需同时容纳跟手行程与自定义负向偏移，
                            //  否则设置 -200 偏移时跟手阶段最多只能到 -160，松手后又跳到 -200。
                            val travel = kotlin.math.max(followMaxVal, kotlin.math.abs(yOffset))
                            val offsetNeeded = -(baseY - motionEvent.y) * factorY + yOffset
                            mHomeHandle.translationY = offsetNeeded.coerceIn(-travel, travel)
                            mHomeHandle.translationX = (-(baseX - motionEvent.x) * factorX)
                                .coerceIn(-travel, travel)
                        }
                    }

                    // 同时处理 ACTION_CANCEL（手势被系统接管时不会收到 UP），避免卡在 PRESSED；
                    // relay 链路可用时 CANCEL 意味着事件流被 system_server pilfer 抢占，
                    // 后续 MOVE/UP 由 relay 通道无缝接管，保持手势态等待 relay UP 继续跟手
                    if ((motionEvent.actionMasked == MotionEvent.ACTION_UP
                                || motionEvent.actionMasked == MotionEvent.ACTION_CANCEL)
                        && motionTriggered
                    ) {
                        if (motionEvent.actionMasked == MotionEvent.ACTION_CANCEL
                            && ChenInputEventDispatcher.isRelayConfirmed()
                        ) {
                            Log.w("Art_Chen", "[HH] CANCEL(pilfer) -> keep PRESSED, wait relay UP")
                            mHandler?.removeCallbacks(pilferFallbackRunnable)
                            mHandler?.postDelayed(pilferFallbackRunnable, 600)
                        } else {
                            Log.w("Art_Chen", "[HH] UP action=${motionEvent.actionMasked} mIsInHome=$mIsInHome")
                            releaseGesture()
                        }
                    }
                    motionEvent.recycle()
                } ?: {
                    motionEvent.recycle()
                }
            }
        }

        fun onUserPresent() {
            if (topActivityObserver == null) return

            val currentTopActivity = queryTopActivity(topActivityObserver!!) ?: return

            if (currentTopActivity.packageName == "com.miui.home") enterHome()
        }

        // Hooks
        // HyperOS4(Android17) 导航栏实现类迁至 navigationbar.views 子包（签名不变）
        val inflaterClass = Reflect.loadClassOrNull(
            "com.android.systemui.navigationbar.views.NavigationBarInflaterView"
        )
        if (inflaterClass != null) {
            if (!isAboveU) {
                val createView = Reflect.findMethod(
                    inflaterClass!!, "createView",
                    parameterTypes = arrayOf<Class<*>>(
                        String::class.java, ViewGroup::class.java, LayoutInflater::class.java
                    )
                )
                createView.intercept { chain ->
                    val result = chain.proceed()
                    val str = chain.args[0] as String
                    if ("home_handle" == extractButton(str)) {
                        mHomeHandleId = (result as View).id
                    }
                    result
                }
            }

            val constructor = Reflect.findConstructor(
                inflaterClass, Context::class.java, AttributeSet::class.java
            )
            constructor.intercept { chain ->
                val result = chain.proceed()
                // 该 Hook 在 SystemUI 启动构造 NavigationBarInflaterView 时执行，
                // 一旦抛异常会导致 SystemUI 启动崩溃循环（表现为间歇性熄屏回锁屏），故整体容错。
                try {
                    mContext = chain.args[0] as Context
                    mHandler = Handler(Looper.getMainLooper())

                    runCatching { ChenInputEventDispatcher.init(mContext!!, XposedRuntime.loader()) }
                    updateSettings()
                    mContext?.let { registerGlassLiveSync(it) }

                    // MODIFIED: 只注册一次，避免多个 NavigationBarInflaterView 导致事件重复处理
                    if (!inputListenerRegistered) {
                        if (ChenInputEventDispatcher.isInited()) {
                            ChenInputEventDispatcher.registerInputEventListener(object : ChenInputEventListener {
                                override fun onInputEvent(inputEvent: InputEvent) {
                                    onInputEvent(inputEvent)
                                }
                            })
                            Log.w("Art_Chen", "ChenInputEventDispatcher registered!")
                        }

                        val eventListener = object : BroadcastReceiver() {
                            override fun onReceive(p0: Context?, p1: Intent?) {
                                if (p1?.action == Intent.ACTION_USER_PRESENT) onUserPresent()
                            }
                        }

                        val eventFilter = IntentFilter(Intent.ACTION_USER_PRESENT)
                        mContext!!.registerReceiver(eventListener, eventFilter)
                        inputListenerRegistered = true
                    }
                } catch (t: Throwable) {
                    Log.e("Art_Chen", "[HomeHandleAnimatorHooker] NavigationBarInflaterView ctor hook failed: $t")
                }
                result
            }

            val inflateLayout = Reflect.findMethod(
                inflaterClass, "inflateLayout", parameterTypes = arrayOf(String::class.java)
            )
            inflateLayout.intercept { chain ->
                val result = chain.proceed()
                // MODIFIED: 容错包裹，避免 inflate 阶段异常拖垮 SystemUI
                try {
                    // init home handle status
                    val mHorizontal =
                        Reflect.getObjectField(chain.thisObject, "mHorizontal") as FrameLayout
                    if (isAboveU && mHomeHandleId == -1) {
                        mHomeHandleId = mContext!!.resources.getIdentifier(
                            "home_handle", "id", mContext?.packageName
                        )
                    }

                    mHomeHandle = mHorizontal.findViewById(mHomeHandleId)

                    if (Reflect.getIntField(chain.thisObject, "mNavBarMode") != 2) {
                        // Not supported. set mHomeHandle to stub view to prevent crash
                        mHomeHandle = TextView(mContext)
                        Toast.makeText(
                            mContext,
                            "MIUI Extra: Please disable Home Handle Anim on Virtual Key Mode !! * 3",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    homeHandleReady = true

                    // Let's Animate to our preset value
                    normalSettings = getSetting(EventType.NORMAL)
                    pressedSettings = getSetting(EventType.PRESSED)
                    onHomeSettings = getSetting(EventType.HOME)
                    useGlass = mainPrefs.getBoolean("chen_home_handle_glass", false)
                    glassApplied = false

                    // Run async
                    mHandler?.post {
                        applyGlassStyle()
                        // MODIFIED: 按当前实际所处状态初始化，避免在桌面重建导航栏时仍用应用内参数
                        val initialType = if (mIsInHome) EventType.HOME else EventType.NORMAL
                        opacityHomeHandle(initialType)
                        animateHomeHandleXYToNormal(initialType)
                        animateZoomTo(
                            normalSettings.scaleX,
                            normalSettings.scaleY,
                            normalSettings.scaleAnimDuration
                        )
                        scheduleGlassRefresh()
                        scheduleReconcile(600)
                        // 启动后按当前应用/桌面状态应用沉浸留白
                        mHandler?.removeCallbacks(immersiveInsetPost)
                        mHandler?.postDelayed(immersiveInsetPost, 300)
                    }
                } catch (t: Throwable) {
                    Log.e("Art_Chen", "[HomeHandleAnimatorHooker] inflateLayout hook failed: $t")
                }
                result
            }
        }

        // MODIFIED: HyperOS4(Android17) NavigationBar 迁至 navigationbar.views 子包；
        //  getBarLayoutParamsForRotation / repositionNavigationBar / setWindowState 与 mNavBarMode /
        //  mShowOrientedHandleForImmersiveMode 字段均保持不变
        val navigationBarClass = Reflect.loadClassOrNull(
            "com.android.systemui.navigationbar.views.NavigationBar"
        )
        if (navigationBarClass != null) {
            val getBarLayoutParams = Reflect.findMethod(
                navigationBarClass, "getBarLayoutParamsForRotation",
                parameterTypes = arrayOf(Int::class.javaPrimitiveType!!)
            )
            getBarLayoutParams.intercept { chain ->
                val result = chain.proceed()
                // 容错包裹
                try {
                    val orientationFor = chain.args[0] as Int
                    val isTurboMode = mainPrefs.getBoolean("chen_home_handle_anim_turbo_mode", false)

                    val lp = result as WindowManager.LayoutParams
                    if (Reflect.getIntField(chain.thisObject, "mNavBarMode") != 2) {
                        if (origBarHeight > 0) {
                            lp.height = origBarHeight
                        }
                        return@intercept result
                    }


                    // MODIFIED: 首次布局（无论方向）也记录原始高度——避免启动即横屏（平板/折叠/横屏开机）
                    //  时 origBarHeight 保持 0，导致横屏导航区判据 y > realHeight 恒假、点击/跟手全部失效
                    if ((orientationFor == 0 || origBarHeight <= 0) && lp.height > 0) {
                        origBarHeight = lp.height
                    }

                    // 扩高导航栏窗口，为跟手 translationY 上移预留行程空间，
                    // 修复「跟手到一定高度手势条被窗口上边缘裁剪消失」。
                    // HyperOS4 实测 origBarHeight=60：Turbo 翻倍(60)与跟手行程(followMax)
                    // 取较大值作为额外高度，跟手关闭且非 Turbo 时保持系统原始高度；
                    // insets 逻辑不受影响，窗口 touchable region 为空不遮挡应用触摸
                    if (orientationFor == 0) {
                        val followEnabledNow = mainPrefs.getBoolean("home_handle_follow_enabled", true)
                        val followMaxNow = mainPrefs.getInt("home_handle_follow_max", 160)
                        val baseExtra = when {
                            isTurboMode && followEnabledNow -> maxOf(origBarHeight, followMaxNow)
                            isTurboMode -> origBarHeight
                            followEnabledNow -> followMaxNow
                            else -> 0
                        }
                        // MODIFIED: 垂直偏移允许负数（向上移动）后，窗口必须向上预留对应行程，
                        //  否则药丸上移会被导航栏窗口裁剪。取三种状态中最大的向上偏移量。
                        var upwardOffset = 0
                        EventType.values().forEach { t ->
                            val offset =
                                mainPrefs.getInt("home_handle_setting_offsety_${t.name.lowercase()}", 0)
                            if (-offset > upwardOffset) upwardOffset = -offset
                        }
                        lp.height = origBarHeight + maxOf(baseExtra, upwardOffset)
                    }

                    lateinit var inset: Insets
                    lateinit var insets: Array<Insets>
                    lateinit var insetsProviderArr: Array<*>
                    lateinit var insetsProviderOverride: Any
                    if (!isAboveU) {
                        insets =
                            Reflect.getObjectField(
                                lp,
                                "providedInternalInsets"
                            ) as Array<Insets>

                        inset = insets[1]
                    } else {
                        // is U
                        insetsProviderArr = Reflect.getObjectField(lp, "providedInsets") as Array<*>
                        insetsProviderOverride = insetsProviderArr[0]!!
                        inset = Reflect.callMethod(insetsProviderOverride, "getInsetsSize") as Insets
                    }

                    val noSpace = mainPrefs.getBoolean("chen_home_handle_no_space", false)
                    if (noSpace && orientationFor == 0) {
                        // MODIFIED: 白名单应用与桌面都不改动 inset，始终保持系统原始占位。
                        //  导航栏对外只有一份全局 inset，不是按应用分发；勾选应用与桌面若取不同值，
                        //  上滑回桌面（顶部包名提前切到 com.miui.home）又取消手势时 inset 会 60→0→60
                        //  反复变化，正在画面里的应用被强制重排，表现为小白条占位抖动；
                        //  从桌面进入应用时首帧也可能先按桌面值布局、下一帧再跳占位。
                        //  勾选应用与桌面取相同值（系统原始值）即可从根源消除这两类抖动，
                        //  只有未勾选的沉浸应用才下发 0。
                        val topPackage = resolveTopPackage()
                        val keepPlaceholder = topPackage == null ||
                            topPackage == "com.miui.home" ||
                            liftApps.contains(topPackage)
                        if (!keepPlaceholder) {
                            inset = if (isAboveU) {
                                Insets.of(inset.left, inset.top, inset.right, 0)
                            } else {
                                // pre-U：底部占位由 top 字段表达
                                Insets.of(inset.left, lp.height, inset.right, 0)
                            }
                        }
                    } else if (isTurboMode) {
                        inset = if (isAboveU) {
                            Insets.of(inset.left, inset.top, inset.right, origBarHeight)
                        } else {
                            Insets.of(inset.left, lp.height - origBarHeight, inset.right, 0)
                        }
                    }
                    if (orientationFor == 0) {
                        barHeight = lp.height
                    }

                    // Apply Inset
                    if (!isAboveU) {
                        insets[1] = inset
                        Reflect.setObjectField(lp, "providedInternalInsets", insets)
                    } else {
                        Reflect.callMethod(insetsProviderOverride, "setInsetsSize", inset)
                        Reflect.setObjectField(lp, "providedInsets", insetsProviderArr)
                    }
                    screenHeight = getScreenHeight(mContext!!)
                    screenRealHeight = getScreenRealHeight(mContext!!)
                } catch (t: Throwable) {
                    Log.e("Art_Chen", "[HomeHandleAnimatorHooker] getBarLayoutParamsForRotation hook failed: $t")
                }
                result
            }

            val reposition = Reflect.findMethod(
                navigationBarClass, "repositionNavigationBar",
                parameterTypes = arrayOf(Int::class.javaPrimitiveType!!)
            )
            reposition.intercept { chain ->
                orientation = chain.args[0] as Int
                navigationBarInstance = chain.thisObject
                chain.proceed()
            }
        }

        val activityChangedNotify =
            if (!ChenUtils.isAboveAndroidVersion(ChenUtils.Companion.AndroidVersion.U)) {
                val utilClass = Reflect.loadClass("com.miui.systemui.util.MiuiActivityUtil")
                Reflect.findMethod(utilClass, "notifyListeners")
            } else {
                // on U
                val observerClass = Reflect.loadClass("com.miui.systemui.functions.MiuiTopActivityObserver")
                Reflect.findMethod(observerClass, "onTaskMovedToFront", paramCount = 1)
            }

        var mLastTopActivity: ComponentName? = null
        var mLastInSmallWindow = false
        activityChangedNotify.intercept { chain ->
            val result = chain.proceed()
            // 容错包裹，避免顶栏切换回调异常拖垮 SystemUI
            try {
                val instance = chain.thisObject ?: return@intercept result
                if (topActivityObserver == null) topActivityObserver = instance

                val currentTopActivity = queryTopActivity(instance) ?: return@intercept result
                currentTopPackage = currentTopActivity.packageName

                val mInSmallWindow = Reflect.getBooleanField(instance, "mInSmallWindow")

                if (mLastInSmallWindow == mInSmallWindow && mLastTopActivity == currentTopActivity) {
                    return@intercept result
                }
                mLastInSmallWindow = mInSmallWindow
                mLastTopActivity = currentTopActivity

                val intent = Intent("chen.action.top_activity.switched")
                intent.`package` = "com.miui.home"
                val mUtilsContext = Reflect.getObjectField(instance, "mContext") as Context

                if (currentTopActivity.packageName == "com.miui.home") {
                    intent.putExtra("isEnteredHome", true)
                    mIsInHome = true
                    enterHome()
                } else {
                    intent.putExtra("isEnteredHome", false)
                    mIsInHome = false
                    leaveHome()
                }
                mUtilsContext.sendBroadcast(intent)
            } catch (t: Throwable) {
                Log.e("Art_Chen", "[HomeHandleAnimatorHooker] top-activity observer hook failed: $t")
            }
            result
        }

        val navigationHandleClass =
            Reflect.loadClass("com.android.systemui.navigationbar.gestural.NavigationHandle")
        val setDarkIntensity = Reflect.findMethod(
            navigationHandleClass, "setDarkIntensity",
            parameterTypes = arrayOf(Float::class.javaPrimitiveType!!)
        )
        setDarkIntensity.intercept { chain ->
            val result = chain.proceed()
            // 系统已根据当前应用底色重算 mPaint 颜色。先记录该最新底色，再叠加用户色调，
            // 保证进入 App / 回到桌面时明暗自适应同步更新，不会沿用旧色压暗。
            captureSystemPaintBase()
            applyGlassPaintTint()
            result
        }

        // 柔光玻璃叠加层：顶部柔光 + 移动镜面高光 + 上下棱边 + 底部折射。
        // Paint / RectF 复用避免每帧分配。
        val glassRimPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        val glassTopGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        val glassBottomGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        val glassSpecularPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        val glassRefractionPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        val glassRimRect = RectF()
        val glassRefractionRect = RectF()
        var glassCacheKey = 0L

        val onDraw = Reflect.findMethod(navigationHandleClass, "onDraw", paramCount = 1)
        onDraw.intercept { chain ->
            val result = chain.proceed()
            if (!useGlass) return@intercept result
            val canvas = chain.args.getOrNull(0) as? Canvas ?: return@intercept result
            runCatching {
                val rect = Reflect.getObjectField(chain.thisObject, "mLastPillRect") as? RectF
                    ?: return@runCatching
                val radius = Reflect.getFloatField(chain.thisObject, "mLastPillRadius")
                val w = rect.width()
                val h = rect.height()
                if (w <= 0f || h <= 0f) return@runCatching

                val density = mHomeHandle.resources.displayMetrics.density
                val stroke = (density * 1.1f).coerceAtLeast(1f)
                val inset = stroke / 2f

                // 跟手位移驱动高光横向移动，形成液态流动感
                val movement = (mHomeHandle.translationX /
                    followMaxVal.coerceAtLeast(1f)).coerceIn(-1f, 1f)
                val specularX = rect.left + w * (0.5f + movement * 0.32f)

                var key = 17L
                key = key * 31 + (rect.left * 4).toLong()
                key = key * 31 + (rect.top * 4).toLong()
                key = key * 31 + (w * 4).toLong()
                key = key * 31 + (h * 4).toLong()
                key = key * 31 + glassTintColor.toLong()
                key = key * 31 + (movement * 48).toInt()
                if (glassCacheKey != key || glassDirty) {
                    glassCacheKey = key
                    glassDirty = false
                    val tint = tintRgb()
                    val edgeA = (glassEdgeStrength * 255 / 100).coerceIn(0, 255)
                    val topRimA = (edgeA * (glassTopLight / 100f)).toInt().coerceIn(0, 255)
                    val bottomRimA = (edgeA * (glassBottomDark / 100f)).toInt().coerceIn(0, 255)
                    val specularA = (glassSheenStrength * 255 / 100).coerceIn(0, 255)

                    // 顶部柔光：上沿白色高光向下快速衰减
                    glassTopGlowPaint.shader = LinearGradient(
                        rect.left, rect.top, rect.left, rect.top + h * 0.62f,
                        intArrayOf(
                            ((topRimA / 2) shl 24) or 0xFFFFFF,
                            ((topRimA / 6) shl 24) or 0xFFFFFF,
                            0x00FFFFFF,
                        ),
                        floatArrayOf(0f, 0.35f, 1f),
                        Shader.TileMode.CLAMP
                    )
                    // 底部折射/压暗：下沿带色调的暗部，增强玻璃厚度感
                    glassBottomGlowPaint.shader = LinearGradient(
                        rect.left, rect.top + h * 0.45f, rect.left, rect.bottom,
                        intArrayOf(
                            0x00000000,
                            ((bottomRimA / 8) shl 24) or tint,
                            ((bottomRimA / 2) shl 24) or tint,
                        ),
                        floatArrayOf(0f, 0.65f, 1f),
                        Shader.TileMode.CLAMP
                    )
                    // 移动镜面高光：液态反光核心
                    val specRadius = (w * 0.42f).coerceAtLeast(h * 1.2f)
                    glassSpecularPaint.shader = RadialGradient(
                        specularX, rect.top + h * 0.28f, specRadius,
                        intArrayOf(
                            ((specularA / 2) shl 24) or 0xFFFFFF,
                            ((specularA / 7) shl 24) or tint,
                            0x00FFFFFF,
                        ),
                        floatArrayOf(0f, 0.45f, 1f),
                        Shader.TileMode.CLAMP
                    )
                    // 棱边：上沿白、下沿深色，左右对称
                    glassRimPaint.shader = LinearGradient(
                        rect.left, rect.top, rect.left, rect.bottom,
                        intArrayOf(
                            (topRimA shl 24) or 0xFFFFFF,
                            0x00FFFFFF,
                            (bottomRimA shl 24) or tint,
                        ),
                        floatArrayOf(0f, 0.5f, 1f),
                        Shader.TileMode.CLAMP
                    )
                }

                // 1) 顶部柔光填充
                glassTopGlowPaint.style = Paint.Style.FILL
                canvas.drawRoundRect(rect, radius, radius, glassTopGlowPaint)
                // 2) 底部折射/压暗填充
                glassBottomGlowPaint.style = Paint.Style.FILL
                canvas.drawRoundRect(rect, radius, radius, glassBottomGlowPaint)
                // 3) 移动镜面高光
                glassSpecularPaint.style = Paint.Style.FILL
                canvas.drawRoundRect(rect, radius, radius, glassSpecularPaint)
                // 4) 外圈棱边
                glassRimRect.set(
                    rect.left + inset, rect.top + inset,
                    rect.right - inset, rect.bottom - inset
                )
                glassRimPaint.style = Paint.Style.STROKE
                glassRimPaint.strokeWidth = stroke
                canvas.drawRoundRect(glassRimRect, radius, radius, glassRimPaint)
                // 5) 底部折射亮线：模拟玻璃下沿的聚光
                if (h > stroke * 4f) {
                    glassRefractionRect.set(
                        rect.left + w * 0.12f,
                        rect.bottom - h * 0.16f,
                        rect.right - w * 0.12f,
                        rect.bottom - h * 0.10f
                    )
                    glassRefractionPaint.shader = LinearGradient(
                        glassRefractionRect.left, glassRefractionRect.top,
                        glassRefractionRect.right, glassRefractionRect.bottom,
                        intArrayOf(0x00FFFFFF, 0xFFFFFFFF.toInt(), 0x00FFFFFF),
                        floatArrayOf(0f, 0.5f, 1f),
                        Shader.TileMode.CLAMP
                    )
                    glassRefractionPaint.style = Paint.Style.FILL
                    glassRefractionPaint.alpha =
                        (glassBottomDark * 255 / 100).coerceIn(0, 255) / 3
                    canvas.drawRoundRect(glassRefractionRect, radius, radius, glassRefractionPaint)
                }
            }
            result
        }

        // MODIFIED: 沉浸态（全屏，如播放软件横屏全屏）自动隐藏小白条。
        //  原实现被旧开关 home_handle_wa_no_space_not_hide 门控，而新版设置界面未暴露该开关，
        //  实际上永远不可用，导致「全屏横屏播放视频时小白条不自动隐藏、需手动上滑」。
        //  现改为：开启沉浸手势栏 (chen_home_handle_no_space) 或显式开关时启用；
        //  并且直接设置 alpha（而非 opacityTo）以避免动画监听器被清除导致后续动画失效。
        if (mainPrefs.getBoolean("home_handle_wa_no_space_not_hide", false)
            || mainPrefs.getBoolean("chen_home_handle_no_space", false)
        ) {
            navigationBarClass?.let { clazz ->
                runCatching {
                    val method = Reflect.findMethod(
                        clazz, "setWindowState",
                        parameterTypes = arrayOf(
                            Int::class.javaPrimitiveType!!,
                            Int::class.javaPrimitiveType!!,
                            Int::class.javaPrimitiveType!!
                        )
                    )
                    method.intercept { chain ->
                        val result = chain.proceed()
                        // 容错：该回调可能在 inflateLayout 之前触发，此时 mHomeHandle 尚未初始化
                        runCatching {
                            navigationBarInstance = chain.thisObject
                            isHidden = Reflect.getBooleanField(
                                chain.thisObject,
                                "mShowOrientedHandleForImmersiveMode"
                            )
                            if (lastIsHidden == isHidden) return@runCatching
                            lastIsHidden = isHidden

                            if (isHidden) {
                                // 全屏沉浸：立即隐藏，并取消进行中的透明度动画避免被重新显示
                                if (this@HomeHandleAnimatorHooker::alphaAnimator.isInitialized
                                    && alphaAnimator.isRunning
                                ) {
                                    alphaAnimator.cancel()
                                }
                                mHomeHandle.alpha = 0f
                                Log.w("Art_Chen", "[HH] immersive on -> hide handle")
                            } else if (!systemHandleHidden) {
                                Log.w("Art_Chen", "[HH] immersive off -> show handle")
                                opacityHomeHandle(if (mIsInHome) EventType.HOME else EventType.NORMAL)
                                scheduleGlassRefresh()
                                scheduleReconcile(400)
                            }
                            // 全屏/退出全屏由系统自身的 updateViewLayout 触发重排，
                            //  inset 只与顶部应用/沉浸开关有关，无需额外延迟重排
                        }.onFailure { Log.w("Art_Chen", "[HH] immersive setWindowState hook error: $it") }
                        result
                    }
                }.onFailure { Log.w("Art_Chen", "[HH] hook setWindowState failed: $it") }
            }
        }

        // MODIFIED: 同步 MIUI 的隐藏状态。
        //  HyperOS4 起手势条的显示/隐藏由 com.android.systemui.navigationbar.HomeHandleVisibilityController
        //  独立维护（沉浸态/锁屏等场景把手势条 view alpha 置 0，纯视图 alpha 即可隐藏）。
        //  模块此前用它自己的透明度动画覆盖了该 alpha，导致全屏/沉浸场景小白条被重新显示（不自动隐藏）。
        //  这里跟随系统状态：systemHandleHidden 既用于阻止模块覆盖隐藏，也用于点击交互判定。
        //  lastSystemHideAlpha 记录 MIUI 最近一次写入的手势条 alpha，用于识别「隐藏→显示」跳变
        //  （computeShouldHide 会先于 setViewAlphaImmediate 更新标志，故不能用标志本身判定跳变）。
        var lastSystemHideAlpha = 1f

        fun onSystemHandleAlpha(alpha: Float) {
            val wasHidden = lastSystemHideAlpha == 0f
            lastSystemHideAlpha = alpha
            val hidden = alpha == 0f
            if (hidden != systemHandleHidden) {
                systemHandleHidden = hidden
                Log.w("Art_Chen", "[HH] systemHandleHidden=$hidden")
                // 注意：底部 inset 只取决于顶部应用与沉浸开关，与手势条隐藏状态无关，
                //  这里不再重排导航栏，避免隐藏/显示动画期间引发额外的布局跳变。
            }
            // 系统由隐藏恢复显示：重新应用模块自定义透明度，
            //  避免恢复后停留在系统 alpha(1.0)，直到下一次事件才同步（透明度跳变）
            if (!hidden && wasHidden) {
                runCatching {
                    if (!isHidden) {
                        opacityHomeHandle(if (mIsInHome) EventType.HOME else EventType.NORMAL)
                        // 与控制中心隐藏再显示的恢复路径保持一致：
                        //  系统重新显示小白条时同步刷新玻璃背景与状态，避免压暗/模糊残留。
                        scheduleGlassRefresh()
                        scheduleReconcile(400)
                    }
                }.onFailure { Log.w("Art_Chen", "[HH] restore opacity after unhide failed: $it") }
            }
        }

        val visCtrlCls = Reflect.loadClassOrNull(
            "com.android.systemui.navigationbar.HomeHandleVisibilityController"
        )
        if (visCtrlCls == null) {
            Log.w("Art_Chen", "[HH] HomeHandleVisibilityController not found, skip hide-state sync")
        } else {
            runCatching {
                val computeShouldHide =
                    Reflect.findMethod(visCtrlCls, "computeShouldHide", paramCount = 0)
                computeShouldHide.intercept { chain ->
                    val result = chain.proceed()
                    val hidden = (result as? Boolean) ?: false
                    val wasHidden = systemHandleHidden
                    systemHandleHidden = hidden
                    // 注意：底部 inset 与隐藏状态无关，不再在此触发导航栏重排，避免过渡期抖动
                    // 系统解除隐藏但未走 setViewAlphaImmediate（updateHomeHandleTransparent
                    // 使用 Folme 动画路径）时，主动恢复模块透明度，避免“应显示却一直不可见”。
                    if (wasHidden && !hidden) {
                        runCatching {
                            if (!isHidden) {
                                opacityHomeHandle(if (mIsInHome) EventType.HOME else EventType.NORMAL)
                                scheduleGlassRefresh()
                            }
                        }.onFailure {
                            Log.w("Art_Chen", "[HH] restore after computeShouldHide failed: $it")
                        }
                    }
                    result
                }
                val setViewAlpha = Reflect.findMethod(
                    visCtrlCls, "setViewAlphaImmediate",
                    parameterTypes = arrayOf(Float::class.javaPrimitiveType!!)
                )
                setViewAlpha.intercept { chain ->
                    val result = chain.proceed()
                    onSystemHandleAlpha(chain.args[0] as Float)
                    result
                }
                hideStateSynced = true
            }.onFailure { Log.w("Art_Chen", "[HH] hook HomeHandleVisibilityController failed: $it") }
        }

        if (mainPrefs.getBoolean("chen_home_handle_no_space", false)) {
            val statusBarCls =
                Reflect.loadClass("com.android.systemui.statusbar.phone.PhoneStatusBarTransitions")
            // HyperOS4(Android17) 已移除 BarTransitions（PhoneStatusBarTransitions 仍在），取不到时静默跳过
            Reflect.loadClassOrNull("com.android.systemui.statusbar.phone.BarTransitions")?.let { barCls ->
                runCatching {
                    val method = Reflect.findMethod(barCls, "applyModeBackground", paramCount = 2)
                    method.intercept { chain ->
                        // ignored status bar transition
                        if (statusBarCls.isInstance(chain.thisObject)) {
                            return@intercept chain.proceed()
                        }

                        val args = chain.args.toTypedArray()
                        when (args[0]) {
                            1, 2, 3, 4 -> args[0] = 0
                        }
                        chain.proceed(args)
                    }
                }.onFailure { Log.w("Art_Chen", "[HH] hook BarTransitions failed: $it") }
            }
        }
    }

    /**
     * 兼容读取当前顶栏 Activity。
     *
     * HyperOS4(Android17) 的顶栏活动信息由 mTopActivity 迁移到
     * mState(MiuiTopActivityObserver$TaskInfoState).topActivity，做新旧字段兼容读取。
     *
     * @param observer MiuiTopActivityObserver 实例
     * @return 当前顶栏 Activity 的 ComponentName，取不到返回 null
     */
    private fun queryTopActivity(observer: Any): ComponentName? {
        return runCatching {
            val state = Reflect.getObjectField(observer, "mState")
            Reflect.getObjectField(state, "topActivity") as ComponentName
        }.getOrNull() ?: runCatching {
            Reflect.getObjectField(observer, "mTopActivity") as ComponentName
        }.getOrNull()
    }

    private fun getScreenHeight(context: Context): Int {
        return context.resources?.displayMetrics?.heightPixels ?: 0
    }

    private var sRealSizes = arrayOfNulls<Point>(2)
    private fun getScreenRealHeight(context: Context): Int {
        var orientation = context.resources?.configuration?.orientation
        orientation = if (orientation == 1) 0 else 1
        if (sRealSizes[orientation] == null) {
            val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val display = windowManager.defaultDisplay
            val point = Point()
            display.getRealSize(point)
            sRealSizes[orientation] = point
        }
        return sRealSizes[orientation]?.y ?: getScreenRealHeight(context)
    }

    private fun getScreenRealWidth(context: Context): Int {
        var orientation = context.resources?.configuration?.orientation
        orientation = if (orientation == 1) 0 else 1
        if (sRealSizes[orientation] == null) {
            val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val display = windowManager.defaultDisplay
            val point = Point()
            display.getRealSize(point)
            sRealSizes[orientation] = point
        }
        return sRealSizes[orientation]?.x ?: getScreenRealWidth(context)
    }


    private fun extractButton(str: String): String {
        return if (!str.contains("[")) str else str.substring(0, str.indexOf("["))
    }

}