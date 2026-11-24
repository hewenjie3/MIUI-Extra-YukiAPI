package moe.chenxy.miuiextra.hooker.systemui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Canvas
import android.graphics.Insets
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Point
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.InputEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.ViewGroup
import moe.chenxy.miuiextra.xposed.Reflect
import moe.chenxy.miuiextra.xposed.XposedRuntime
import moe.chenxy.miuiextra.xposed.intercept
import moe.chenxy.miuiextra.data.prefs.PrefsLiveSync
import moe.chenxy.miuiextra.util.ChenUtils
import moe.chenxy.miuiextra.data.prefs.GlassSettings
import kotlin.math.abs
import kotlin.math.roundToInt
import java.lang.reflect.Field


object HomeHandleAnimatorHooker {
    /** libxposed 远程配置只读视图，框架实时同步 App 侧写入 */
    private class Prefs(private val group: String) {
        fun getBoolean(key: String, def: Boolean): Boolean =
            XposedRuntime.prefBoolean(group, key, def)

        fun getInt(key: String, def: Int): Int =
            XposedRuntime.prefInt(group, key, def)
    }

    private val mainPrefs = Prefs("chen_main_settings")

    /** 玻璃开启时药丸保留的底色透明度，0 表示完全交给原生材质 */
    private const val GLASS_TINT_ALPHA = 0

    /** 玻璃药丸目标高度：4dp 薄条放不下折射带，6dp 才能形成「厚边薄心」 */
    private const val PILL_HEIGHT_DP = 6f

    /** 宽度同步收窄，把 27:1 的长条拉回约 16:1 的胶囊比例 */
    private const val PILL_WIDTH_RATIO = 0.94f

    /** 镜面线固定 1px：按 dp 换算在 3x 屏会变成 2px，反而读成描边 */
    private const val GLASS_HAIRLINE_PX = 1f

    /** 光边开关、强度（0-0.2，对应设置页 0-20%）与背景明暗程度（0 浅 - 1 深） */
    @Volatile
    private var glassSurfaceEnabled = false

    @Volatile
    private var glassSurfaceStrength = 0.09f

    @Volatile
    private var glassDarkIntensity = 0f

    /** 系统原始药丸高度（px）与对应密度：几何放大基准，避免锁到按压动画的收缩值 */
    @Volatile
    private var pillBaseHeightPx = 0f

    @Volatile
    private var pillBaseDensity = 0f

    /** 候选基准高度与首次出现时刻：连续两次相同采样且间隔足够才锁定，过滤动画中的瞬时值 */
    private var pendingBaseHeight = 0f
    private var pendingBaseAt = 0L

    /** 药丸几何字段（NavigationHandle 公共字段，安装 onDraw hook 时缓存） */
    private var pillRectField: Field? = null
    private var pillRadiusField: Field? = null

    private val glassTintPaint = Paint().apply {
        isAntiAlias = true
        style = Paint.Style.FILL
    }

    private val glassSheenPaint = Paint().apply {
        isAntiAlias = true
        style = Paint.Style.FILL
    }

    private val glassCapPaint = Paint().apply {
        isAntiAlias = true
        style = Paint.Style.FILL
    }

    private val glassBottomPaint = Paint().apply {
        isAntiAlias = true
        style = Paint.Style.FILL
    }

    private val glassSpecularPaint = Paint().apply {
        isAntiAlias = true
        style = Paint.Style.STROKE
        strokeWidth = GLASS_HAIRLINE_PX
    }

    /** 渐变缓存：仅在药丸高度/明暗/强度变化时重建，避免每帧分配 */
    private var glassSheenGradient: LinearGradient? = null
    private var glassSpecularGradient: LinearGradient? = null
    private var glassBottomGradient: LinearGradient? = null
    private var glassCapGradient: RadialGradient? = null
    private var glassCacheHeight = -1f
    private var glassCacheRadius = -1f
    private var glassCacheDark = -1f
    private var glassCacheStrength = -1f

    /** 最近一次配置广播里的液态玻璃键值（编码格式）：广播可能先于远程 prefs 镜像到达，取值时优先用它 */
    private val lastGlassValues = HashMap<String, String>(32)

    /** 优先读广播快照，缺失时回落到远程 prefs */
    private fun glassPrefInt(key: String, def: Int): Int =
        lastGlassValues[key]?.let { PrefsLiveSync.decodeInt(it, def) } ?: mainPrefs.getInt(key, def)

    private fun glassPrefBoolean(key: String, def: Boolean): Boolean =
        lastGlassValues[key]?.let { PrefsLiveSync.decodeBoolean(it, def) }
            ?: mainPrefs.getBoolean(key, def)

    /** 按设置页开关/强度刷新镜面层；强度即顶部高光的基准不透明度 */
    private fun updateGlassSurface(view: View) {
        val enabled = glassPrefInt(GlassSettings.KEY_BORDER_ENABLED, 1) != 0
        val strength = glassPrefInt(
            GlassSettings.KEY_BORDER_STRENGTH,
            GlassSettings.BORDER_STRENGTH_DEFAULT,
        ).coerceIn(0, GlassSettings.BORDER_STRENGTH_MAX)
        glassSurfaceEnabled = enabled && strength > 0
        glassSurfaceStrength = strength / 100f
        clearGlassGradients()
        view.invalidate()
    }

    private fun clearGlassGradients() {
        glassSheenGradient = null
        glassSpecularGradient = null
        glassBottomGradient = null
        glassCapGradient = null
    }

    private fun whiteAlpha(alpha: Float): Int =
        ((alpha.coerceIn(0f, 1f) * 255f).toInt() shl 24) or 0x00FFFFFF

    private fun blackAlpha(alpha: Float): Int =
        (alpha.coerceIn(0f, 1f) * 255f).toInt() shl 24

    /**
     * 按目标高度等比放大系统药丸几何。
     * 只作用于玻璃轮廓与自绘叠加层，系统侧 mLastPillRect 保持原值，
     * 按压/脉冲动画的收缩比例因此不受影响。
     */
    private fun scaledPillRect(view: View, raw: RectF): RectF {
        val density = view.resources.displayMetrics.density
        // 只取首次测得的静止高度：按压/脉冲期间系统可能临时改变药丸高度，
        // 反复取最大值会把基准锁到动画峰值上，导致常态药丸永远偏小。
        // 换屏/多显示器时密度变化，需要重新学习基准。
        if (pillBaseHeightPx <= 0f || density != pillBaseDensity) {
            val now = SystemClock.uptimeMillis()
            val sample = raw.height()
            // 连续两次（间隔 ≥120ms）采到同一高度才认为处于静止状态，
            // 避免首帧恰好落在按压/脉冲动画中把基准锁成收缩值
            if (sample > 0f && abs(sample - pendingBaseHeight) < 0.5f &&
                now - pendingBaseAt >= 120L
            ) {
                pillBaseHeightPx = sample
                pillBaseDensity = density
            } else {
                pendingBaseHeight = sample
                pendingBaseAt = now
            }
        }
        val base = if (pillBaseHeightPx > 0f) pillBaseHeightPx else raw.height()
        val target = PILL_HEIGHT_DP * density
        val heightScale = if (base > 0f) (target / base).coerceIn(1f, 2.2f) else 1f
        val halfWidth = raw.width() * PILL_WIDTH_RATIO / 2f
        val halfHeight = raw.height() * heightScale / 2f
        val centerX = raw.centerX()
        val centerY = raw.centerY()
        return RectF(
            centerX - halfWidth, centerY - halfHeight,
            centerX + halfWidth, centerY + halfHeight,
        )
    }

    /**
     * 玻璃表面叠加：基础染色 + 顶面柔光 + 端部受光 + 底部厚度阴影 + 单向镜面线。
     * 全部使用连续渐变，不画同心描边、不做多段填充——
     * 薄片上任何一条平行线都会被读成「刻度」，这是上一版棱角感的根源。
     */
    private fun drawGlassSurface(canvas: Canvas, view: View) {
        val raw = pillRectField?.get(view) as? RectF ?: return
        val rawRadius = pillRadiusField?.getFloat(view) ?: return
        if (raw.width() <= 0f || raw.height() <= 0f || rawRadius <= 0f) return
        val rect = scaledPillRect(view, raw)
        val width = rect.width()
        val height = rect.height()
        if (width <= 0f || height <= 0f) return
        val radius = minOf(height / 2f, rawRadius * (height / raw.height())).coerceAtLeast(0f)
        val strength = glassSurfaceStrength.coerceIn(0f, 0.2f) / 0.2f
        val dark = glassDarkIntensity.coerceIn(0f, 1f)

        if (glassSpecularGradient == null ||
            abs(height - glassCacheHeight) > 0.5f ||
            abs(radius - glassCacheRadius) > 0.5f ||
            abs(dark - glassCacheDark) > 0.05f ||
            abs(strength - glassCacheStrength) > 0.02f
        ) {
            glassCacheHeight = height
            glassCacheRadius = radius
            glassCacheDark = dark
            glassCacheStrength = strength
            val specular = 0.14f + 0.26f * strength
            // 镜面：顶部最亮，腰线仅剩 8%，下半段归零，天然避免闭环描边
            glassSpecularGradient = LinearGradient(
                0f, 0f, 0f, height,
                intArrayOf(
                    whiteAlpha(specular * (1f + 0.25f * dark)),
                    whiteAlpha(specular * 0.42f),
                    whiteAlpha(specular * 0.08f),
                    whiteAlpha(0f),
                ),
                floatArrayOf(0f, 0.3f, 0.52f, 0.68f),
                Shader.TileMode.CLAMP,
            )
            // 顶面柔光：环境光在上表面的漫反射，按高斯式衰减，取代原来的多峰填充
            val sheen = specular * 0.42f
            glassSheenGradient = LinearGradient(
                0f, 0f, 0f, height,
                intArrayOf(
                    whiteAlpha(sheen),
                    whiteAlpha(sheen * 0.62f),
                    whiteAlpha(sheen * 0.22f),
                    whiteAlpha(0f),
                ),
                floatArrayOf(0f, 0.22f, 0.5f, 0.72f),
                Shader.TileMode.CLAMP,
            )
            // 底部内阴影：背面折射带收拢形成的厚度线索，峰值不超过 10%
            val bottom = 0.035f + 0.055f * dark + 0.02f * strength
            glassBottomGradient = LinearGradient(
                0f, 0f, 0f, height,
                intArrayOf(
                    blackAlpha(0f),
                    blackAlpha(0f),
                    blackAlpha(bottom * 0.45f),
                    blackAlpha(bottom),
                ),
                floatArrayOf(0f, 0.62f, 0.86f, 1f),
                Shader.TileMode.CLAMP,
            )
            // 端部受光：圆心锚定端部圆心、半径取药丸半径，圆正好内切胶囊不会溢出
            glassCapGradient = RadialGradient(
                0f, 0f, radius.coerceAtLeast(1f),
                intArrayOf(whiteAlpha(specular * 0.26f), whiteAlpha(0f)),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        val sheenGradient = glassSheenGradient ?: return
        val specularGradient = glassSpecularGradient ?: return
        val bottomGradient = glassBottomGradient ?: return
        val capGradient = glassCapGradient ?: return
        canvas.save()
        canvas.translate(rect.left, rect.top)
        // 基础染色：亮背景压 2%、暗背景提 5%，避免只剩「纯透明」
        glassTintPaint.color = if (dark > 0.5f) whiteAlpha(0.05f) else blackAlpha(0.02f)
        canvas.drawRoundRect(0f, 0f, width, height, radius, radius, glassTintPaint)

        glassSheenPaint.shader = sheenGradient
        canvas.drawRoundRect(0f, 0f, width, height, radius, radius, glassSheenPaint)

        // 端部受光：两端各画一个内切圆，曲率越大的位置越亮
        glassCapPaint.shader = capGradient
        canvas.save()
        canvas.translate(radius, height / 2f)
        canvas.drawCircle(0f, 0f, radius, glassCapPaint)
        canvas.restore()
        canvas.save()
        canvas.translate(width - radius, height / 2f)
        canvas.drawCircle(0f, 0f, radius, glassCapPaint)
        canvas.restore()

        glassBottomPaint.shader = bottomGradient
        canvas.drawRoundRect(0f, 0f, width, height, radius, radius, glassBottomPaint)

        // 单向镜面：一条 1px 线，顶部最亮，到下半段自然消失
        val halfLine = GLASS_HAIRLINE_PX / 2f
        glassSpecularPaint.shader = specularGradient
        canvas.drawRoundRect(
            halfLine, halfLine, width - halfLine, height - halfLine,
            (radius - halfLine).coerceAtLeast(0f),
            (radius - halfLine).coerceAtLeast(0f),
            glassSpecularPaint,
        )
        canvas.restore()
    }

    /** 系统 notification_glass_params_normal（42 项），所有可调参数都以它为基准。 */
    private val GLASS_BASELINE = floatArrayOf(
        0.67f, 0.16f, 0.09f, 0f, 0.24f, 1.4f, -0.02f, 0.3f, 0.6f, 1f,
        0.03f, 1f, 1f, 1f, 0.1f, 0.2f, 0.3f, 1f, 1f, 72f, 3.8f, 80f, 800f,
        1.2f, 1f, -0.4f, 0.6f, -0.8f, 1.4f, 0.7f, 0.8f, 1.15f, 4f, 2f,
        0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f,
    )

    /**
     * 药丸专用玻璃基线：系统 notification_glass_params_normal 按通知卡片的高度标定，
     * 直接套到 6dp 薄条上，折射带宽度会超过整条高度而糊成奶白。
     * 这里按光学尺寸重标：边缘带 ≤ 40% 高度、厚度 ≤ 20% 高度，保留中间清晰窗口。
     */
    private fun pillGlassBaseline(density: Float): FloatArray {
        val pillHeightPx = PILL_HEIGHT_DP * density
        return GLASS_BASELINE.copyOf().apply {
            this[4] = 0.10f                                  // luminance 明度混合
            this[5] = 1.55f                                  // saturation 材质饱和度
            this[6] = 0.02f                                  // brightness 混合亮度
            this[7] = 0.16f                                  // darker 压暗强度
            this[14] = 0.05f                                 // alpha 内层不透明度
            this[19] = (pillHeightPx * 0.40f).coerceIn(5f, 12f)   // edge 边缘宽度
            this[21] = (pillHeightPx * 0.20f).coerceIn(2f, 6f)    // thickness 光学厚度
            this[24] = 0.7f                                  // edge_feather 边缘羽化
            this[28] = 0.9f                                  // light 高光强度
            this[32] = 2.2f                                  // refraction 折射率
            this[33] = 1.35f                                 // background_saturation 背景饱和度
            this[34] = 0.02f                                 // background_brightness 背景亮度
            this[35] = 0f                                    // burn 背景烧灼
        }
    }

    private fun softGlassBlur(radius: Int, percent: Int): Int =
        if (percent == 100 || radius == 0) radius
        else (radius * percent.coerceIn(0, 200) / 100f).roundToInt().coerceIn(0, 500)

    private fun softGlassScale(percent: Int): Float =
        if (percent == 100) 1f else (percent.coerceIn(0, 200) / 100f).coerceIn(0f, 1f)

    /** 按设置页参数（百分比调整）在给定基线上生成最终 42 项材质。 */
    private fun buildGlassParams(baseline: FloatArray, read: (String, Int) -> Int): FloatArray {
        val out = baseline.copyOf()
        GlassSettings.params.forEach { param ->
            if (param.slot < 0) return@forEach
            val delta = read(param.prefKey, param.def)
            if (delta == 0) return@forEach
            val applied = if (param.invert) -delta else delta
            val base = baseline[param.slot]
            out[param.slot] = (if (base == 0f) applied / 100f else base * (1f + applied / 100f))
                .coerceIn(param.boundMin, param.boundMax)
        }
        return out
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

    /**
     * 当前动画目标值。
     * 同一目标被重复下发（enterHome/leaveHome/reconcile 等固定时机重放）时不再打断进行中的动画，
     * 否则可配置时长越长、被截断越早，表现为弹性峰值随「时长」变化而不是只改变速度。
     */
    private var targetScaleX = 1f
    private var targetScaleY = 1f
    private var targetX = 0f
    private var targetY = 0f
    private var targetAlpha = 1f

    private lateinit var normalSettings: HomeHandleSettings
    private lateinit var pressedSettings: HomeHandleSettings
    private lateinit var onHomeSettings: HomeHandleSettings

    @SuppressLint("DiscouragedApi", "UnspecifiedRegisterReceiverFlag") // API 33 以下 registerReceiver 分支无 flag 要求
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
        // 液态玻璃：当前是否已应用、当前是否可应用、开启前的药丸透明度
        var glassApplied = false
        var glassEligible = true
        var savedPaintAlpha = -1
        var disableHomeHandleMovement = mainPrefs.getBoolean("home_handle_disable_move_event", false)
        // 「跟手」开关与跟手行程（像素），替代原先被夹在 ±36px 内、几乎无效的移动逻辑
        var followEnabled = mainPrefs.getBoolean("home_handle_follow_enabled", true)
        var followMaxVal = mainPrefs.getInt("home_handle_follow_max", 160).toFloat()
        /** Turbo 开关：随配置广播缓存，避免每个 MOVE 事件都读远程配置 */
        var turboMode = mainPrefs.getBoolean("chen_home_handle_anim_turbo_mode", false)

        var homeHandleReady = false
        var liveSyncRegistered = false
        // 模块目标不透明度（0-1）。系统会多次把手势条 alpha 写回 1.0，
        // 通过 NavigationHandle.setAlpha hook 统一乘上该系数，保证透明度不被系统覆盖。
        var moduleAlpha = 1f
        // 模块自身写 alpha 时置位，hook 内据此跳过多余缩放，避免二次相乘。
        var internalAlphaWrite = false
        // 设置页动画参数实时预览回调（在状态机函数定义完成后赋值）
        var animPreview: (() -> Unit)? = null
        val animPreviewPost = Runnable { animPreview?.invoke() }
        // 预览时若目标值与当前值一致（只改了时长），用这些标志制造可见的起始差值演示时长
        var previewDemoAlpha = false
        var previewDemoScale = false
        var previewDemoXy = false
        // 上一次广播的动画参数快照，用于识别「只改了时长」的场景
        val lastPreviewValues = HashMap<String, String>(32)
        // 最近一次 setWindowState 回调的 NavigationBar 实例，用于纠偏时重新读取沉浸标志
        var navigationBarInstance: Any? = null
        // 输入监听/解锁广播只注册一次：导航栏可能构造多个 NavigationBarInflaterView，
        // 重复注册会让每个触摸事件被处理 3 次，引发透明度/缩放动画互相打断（偶发状态异常）。
        var inputListenerRegistered = false
        var userPresentReceiverRegistered = false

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

        // ===== 液态玻璃（OS4 原生 MiGlass 材质 + HyperChanger 预设参数） =====
        fun callGlassMethod(view: View, name: String, vararg args: Any?): Boolean =
            runCatching { Reflect.callMethod(view, name, *args); true }.getOrDefault(false)

        /**
         * 覆盖窗必须显式开启窗口级背景采样，玻璃材质才能折射窗口后的画面；
         * 被系统拒绝时补写 ViewRootImpl 白名单（与 HyperChanger Portal 玻璃一致）。
         */
        fun enablePassWindowBlur(view: View): Boolean {
            val enabled = runCatching {
                Reflect.callMethod(view, "setPassWindowBlurEnabled", true) != false
            }.getOrDefault(false)
            if (enabled) return true
            return runCatching {
                val root = Reflect.callMethod(view, "getViewRootImpl")
                if (root != null) {
                    val field = Reflect.findField(root.javaClass, "mPassWindowBlurFilterData")
                    val previous = field.get(root) as? String
                    val pkg = view.context.packageName
                    if (previous != null && !previous.contains(pkg)) field.set(root, "$previous,$pkg")
                }
                Reflect.callMethod(view, "setPassWindowBlurEnabled", true) != false
            }.getOrDefault(false)
        }

        /** 玻璃轮廓取放大后的药丸几何，按压/脉冲动画时同步跟随。 */
        val glassOutlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                runCatching {
                    val rect = Reflect.callMethod(view, "getPillRect") as RectF
                    val radius = (Reflect.callMethod(view, "getPillRadius") as? Float) ?: 0f
                    if (rect.width() > 0f && rect.height() > 0f) {
                        val pill = scaledPillRect(view, rect)
                        val pillRadius =
                            minOf(pill.height() / 2f, radius * (pill.height() / rect.height()))
                        outline.setRoundRect(
                            pill.left.toInt(), pill.top.toInt(),
                            pill.right.toInt(), pill.bottom.toInt(), pillRadius
                        )
                    } else {
                        outline.setEmpty()
                    }
                }.onFailure { outline.setEmpty() }
            }
        }

        /** 导航栏窗口高度变化（跟手/偏移/旋转）后重新生成玻璃轮廓与 SDF 尺寸。 */
        val glassLayoutListener = View.OnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
            if (glassApplied) {
                if (view.width > 0 && view.height > 0) {
                    runCatching {
                        Reflect.callMethod(
                            view, "setMiGlassSdfMaxSize",
                            view.width.toFloat(), view.height.toFloat()
                        )
                    }
                }
                view.invalidateOutline()
            }
        }

        fun clearHomeHandleGlass(view: View) {
            callGlassMethod(view, "setMiGlass", FloatArray(GLASS_BASELINE.size))
            callGlassMethod(view, "setMiViewMaterialType", 0)
            callGlassMethod(view, "setMiViewBlurMode", 0)
            callGlassMethod(view, "setMiBackgroundBlurMode", 0)
            callGlassMethod(view, "setMiBackgroundBlurRadius", 0)
            callGlassMethod(view, "setMiBackgroundBlurScaleRatio", 1f)
            callGlassMethod(view, "clearMiBackgroundBlendColor")
            callGlassMethod(view, "setMiBackgroundBlurEnhanceFlag", 0, 8192)
            callGlassMethod(view, "setPassWindowBlurEnabled", false)
            view.outlineProvider = ViewOutlineProvider.BACKGROUND
            view.clipToOutline = false
            view.removeOnLayoutChangeListener(glassLayoutListener)
            if (savedPaintAlpha >= 0) {
                (Reflect.getObjectField(view, "mPaint") as? Paint)?.alpha = savedPaintAlpha
                savedPaintAlpha = -1
            }
            glassApplied = false
            glassSurfaceEnabled = false
            clearGlassGradients()
            view.invalidateOutline()
            view.invalidate()
        }

        fun applyHomeHandleGlass(force: Boolean = false) {
            if (!homeHandleReady || !glassEligible) {
                if (force) Log.w("Art_Chen", "[HH] glass apply skipped: ready=$homeHandleReady eligible=$glassEligible")
                return
            }
            val want = glassPrefBoolean(GlassSettings.KEY_ENABLED, false)
            if (force) Log.w("Art_Chen", "[HH] glass apply want=$want applied=$glassApplied")
            if (!force && want == glassApplied) return
            val view = mHomeHandle
            if (!want) {
                if (glassApplied) clearHomeHandleGlass(view)
                return
            }
            updateGlassSurface(view)
            val paint = runCatching { Reflect.getObjectField(view, "mPaint") as? Paint }.getOrNull()
            val density = view.resources.displayMetrics.density
            val params = buildGlassParams(pillGlassBaseline(density)) { key, def ->
                glassPrefInt(key, def)
            }
            // 旧版本存下的边缘/厚度远大于薄片可容纳的光学尺寸，按几何上限收敛，
            // 否则折射带会铺满整条，视觉上又退回「奶白」。
            val pillHeightPx = PILL_HEIGHT_DP * density
            params[19] = params[19].coerceIn(0f, pillHeightPx * 0.55f)
            params[21] = params[21].coerceIn(0f, pillHeightPx * 0.30f)
            val refractionBlur = mainPrefs.getInt(GlassSettings.PREFIX + "refraction_blur", 0)
            val bgBlur = mainPrefs.getInt(GlassSettings.PREFIX + "background_blur", 60)
            val bgScale = mainPrefs.getInt(GlassSettings.PREFIX + "background_scale", 32)
            val bgOpacity = mainPrefs.getInt(GlassSettings.PREFIX + "background_opacity", 53)
            // 先用药丸轮廓限定材质范围，再开启背景采样/模糊与玻璃材质
            if (!glassApplied) {
                view.outlineProvider = glassOutlineProvider
                view.clipToOutline = true
                view.addOnLayoutChangeListener(glassLayoutListener)
            }
            enablePassWindowBlur(view)

            var ok = callGlassMethod(view, "setMiBackgroundBlurMode", 1)
            ok = callGlassMethod(view, "setMiBackgroundBlurRadius", softGlassBlur(40, bgBlur)) and ok
            ok = callGlassMethod(view, "setMiBackgroundBlurScaleRatio", softGlassScale(bgScale)) and ok
            ok = callGlassMethod(view, "setMiViewBlurMode", 1) and ok
            ok = callGlassMethod(
                view, "setMiGlassBlurRadius",
                softGlassBlur(36, refractionBlur), softGlassBlur(72, refractionBlur)
            ) and ok
            ok = callGlassMethod(view, "setMiViewMaterialType", 1) and ok
            ok = callGlassMethod(view, "setMiGlass", params) and ok
            if (!ok) {
                clearHomeHandleGlass(view)
                return
            }
            // 系统 setGlassOutlineEnable 使用的标志位：让材质按药丸轮廓生成
            callGlassMethod(view, "setMiBackgroundBlurEnhanceFlag", 8192, 8192)
            // background.opacity：以系统自适应底色做底色混合
            if (paint != null) {
                callGlassMethod(view, "clearMiBackgroundBlendColor")
                callGlassMethod(
                    view, "addMiBackgroundBlendColor",
                    ((softGlassBlur(10, bgOpacity) * 255 / 100) shl 24) or (paint.color and 0x00FFFFFF), 101
                )
            }
            val width = view.width
            val height = view.height
            if (width > 0 && height > 0) {
                callGlassMethod(view, "setMiGlassSdfMaxSize", width.toFloat(), height.toFloat())
            }
            // 实心药丸交给原生材质，避免盖住玻璃
            if (paint != null) {
                if (savedPaintAlpha < 0) savedPaintAlpha = paint.alpha
                paint.alpha = GLASS_TINT_ALPHA
            }
            glassApplied = true
            view.invalidateOutline()
            view.invalidate()
        }

        /**
         * 注册配置实时同步接收器：设置页修改参数后立即生效，无需重启 SystemUI。
         */
        fun registerLiveSync(ctx: Context) {
            if (liveSyncRegistered) return
            runCatching {
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(context: Context?, intent: Intent?) {
                        if (intent?.getStringExtra(PrefsLiveSync.EXTRA_PREFS_NAME) != "chen_main_settings") return
                        @Suppress("UNCHECKED_CAST")
                        val map = intent.getSerializableExtra(PrefsLiveSync.EXTRA_PREFS_MAP)
                            as? Map<String, String> ?: return
                        // 液态玻璃开关或参数变化后立即重建/清理材质
                        var glassChanged = false
                        map.forEach { (key, value) ->
                            if (GlassSettings.isGlassKey(key) && lastGlassValues.put(key, value) != value) {
                                glassChanged = true
                            }
                        }
                        if (glassChanged) applyHomeHandleGlass(force = true)
                        // 识别本次真正变化的动画参数：只改时长时当前值与目标值相同，
                        // 需要额外制造起始差值，否则动画没有可见效果。
                        val state = if (mIsInHome) "home" else "normal"
                        val firstSnapshot = lastPreviewValues.isEmpty()
                        val changed = map.entries
                            .filter { it.key.startsWith("home_handle_setting_") }
                            .filter { lastPreviewValues[it.key] != it.value }
                        changed.forEach { lastPreviewValues[it.key] = it.value }
                        previewDemoAlpha = !firstSnapshot &&
                            changed.any { it.key == "home_handle_setting_duration_alpha_$state" }
                        previewDemoScale = !firstSnapshot &&
                            changed.any { it.key == "home_handle_setting_duration_scale_$state" }
                        previewDemoXy = !firstSnapshot &&
                            changed.any { it.key == "home_handle_setting_duration_xy_$state" }
                        // 沉浸开关 / 占位白名单已下沉到 system_server 逐窗口处理，此处无需再刷新
                        // 动画参数实时预览：设置页修改缩放/偏移/时长后立即按当前状态重放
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
                liveSyncRegistered = true
                Log.w("Art_Chen", "[HH] live sync registered")
            }.onFailure { Log.w("Art_Chen", "[HH] register live sync failed: $it") }
        }

        fun updateSettings() {
            // 远程配置由框架实时同步，每次调用都读取最新值
            normalSettings = getSetting(EventType.NORMAL)
            pressedSettings = getSetting(EventType.PRESSED)
            onHomeSettings = getSetting(EventType.HOME)

            disableHomeHandleMovement = mainPrefs.getBoolean("home_handle_disable_move_event", false)
            followEnabled = mainPrefs.getBoolean("home_handle_follow_enabled", true)
            followMaxVal = mainPrefs.getInt("home_handle_follow_max", 160).toFloat()
            turboMode = mainPrefs.getBoolean("chen_home_handle_anim_turbo_mode", false)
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
            if (!homeHandleReady) return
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
            // 同一缩放目标已在动画中：不打断，让当前动画按自身时长走完
            if (zoomXAnimator.isRunning && targetScaleX == scaleX && targetScaleY == scaleY) return
            targetScaleX = scaleX
            targetScaleY = scaleY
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
            if (!homeHandleReady) return
            if (!this::xAnimator.isInitialized) {
                xAnimator = ValueAnimator()
                xAnimator.addUpdateListener {
                    mHomeHandle.translationX = it.animatedValue as Float
                }
            }
            // 同一位移目标已在动画中：不打断，让当前动画按自身时长走完
            if (xAnimator.isRunning && targetX == offset) return
            targetX = offset
            // Turbo 模式使用更强弹性插值器，松手回落带明显回弹
            xAnimator.interpolator =
                if (mainPrefs.getBoolean("chen_home_handle_anim_turbo_mode", false))
                    PathInterpolator(0.34f, 1.88f, 0.64f, 1f)
                else
                    PathInterpolator(0.39f, 1.58f, 0.44f, 1.07f)
            xAnimator.duration = duration
            xAnimator.setFloatValues(mHomeHandle.translationX, offset)

            xAnimator.start()
        }

        fun animateHomeHandleY(duration: Long, offset: Float) {
            if (!homeHandleReady) return
            if (!this::yAnimator.isInitialized) {
                yAnimator = ValueAnimator()
                yAnimator.addUpdateListener {
                    mHomeHandle.translationY = it.animatedValue as Float
                }
            }
            // 同一位移目标已在动画中：不打断，让当前动画按自身时长走完
            if (yAnimator.isRunning && targetY == offset) return
            targetY = offset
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
            if (this::xAnimator.isInitialized) xAnimator.cancel()
            if (this::yAnimator.isInitialized) yAnimator.cancel()
        }

        fun settingsFor(type: EventType): HomeHandleSettings = when (type) {
            EventType.NORMAL -> normalSettings
            EventType.HOME -> onHomeSettings
            EventType.PRESSED -> pressedSettings
        }

        fun animateHomeHandleXYToNormal(type: EventType) {
            val setting = settingsFor(type)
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
            // 模块主动写 alpha：绕过 setAlpha hook 的透明度系数，避免二次相乘
            internalAlphaWrite = true
            mHomeHandle.alpha = it.animatedValue as Float
            internalAlphaWrite = false
        }

        /** 读取状态对应的目标不透明度（transDegree 越大越透明）。 */
        fun targetAlphaOf(type: EventType): Float =
            1f - settingsFor(type).transDegree.toFloat() / 100f

        fun opacityHomeHandle(type: EventType) {
            if (!homeHandleReady) return
            updateSettings()

            // MODIFIED: 系统要求隐藏、或模块自身处于沉浸隐藏(isHidden)时，不执行透明度动画（保持隐藏），
            //  避免全屏/沉浸/锁屏场景把已隐藏的小白条重新显示出来（全屏不自动隐藏问题）。
            if (systemHandleHidden || isHidden) {
                if (this::alphaAnimator.isInitialized && alphaAnimator.isRunning) alphaAnimator.cancel()
                internalAlphaWrite = true
                mHomeHandle.alpha = 0f
                internalAlphaWrite = false
                return
            }

            if (!this::alphaAnimator.isInitialized) {
                alphaAnimator = ValueAnimator()
                alphaAnimator.addUpdateListener(doOnOpacityUpdate)
            }

            val setting = settingsFor(type)
            val to = targetAlphaOf(type).coerceIn(0f, 1f)
            moduleAlpha = to
            // 同一透明度目标已在动画中：不打断，让当前动画按自身时长走完
            if (!alphaAnimator.isRunning || targetAlpha != to) {
                targetAlpha = to
                // 直接 cancel 当前动画后按目标状态执行，保证松手回落一定发生
                if (alphaAnimator.isRunning) {
                    alphaAnimator.cancel()
                }
                // 过渡时长统一取目标状态的「透明程度时长」，参数与实际观感一一对应
                alphaAnimator.duration = setting.alphaAnimDuration
                alphaAnimator.setFloatValues(mHomeHandle.alpha, to)

                mHandler?.removeCallbacks(opacityHomeHandleRunnable)
                mHandler?.post(opacityHomeHandleRunnable)
            }

            val squash = if (type == EventType.PRESSED &&
                mainPrefs.getBoolean("chen_home_handle_anim_turbo_mode", false)
            ) 0.7f else 1f
            animateZoomTo(setting.scaleX, setting.scaleY * squash, setting.scaleAnimDuration)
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

        fun releaseGesture() {
            val eventType = if (!mIsInHome) EventType.NORMAL else EventType.HOME
            opacityHomeHandle(eventType)
            animateHomeHandleXYToNormal(eventType)
            motionTriggered = false
        }

        fun leaveHome() {
            opacityHomeHandle(EventType.NORMAL)
            animateHomeHandleXYToNormal(EventType.NORMAL)
            scheduleReconcile(400)
            scheduleReconcile(1200)
            // MODIFIED: 同步下发 inset，确保应用首帧就按目标占位布局，避免先沉浸再抬高的闪烁
            applyInsetImmediately()
        }
        fun enterHome() {
            // Opacity after current motion released
            if (!motionTriggered) {
                opacityHomeHandle(EventType.HOME)
                animateHomeHandleXYToNormal(EventType.HOME)
            }
            scheduleReconcile(400)
            scheduleReconcile(1200)
            // MODIFIED: 同步下发 inset，回桌面时同样不留旧占位的一帧
            applyInsetImmediately()
        }

        // 设置页动画参数实时预览：按当前所处状态（应用内/桌面）立即重放一次。
        // 只改时长时当前值与目标值相同，先写入一个可见的起始差值再动画，时长变化才能被观察到。
        animPreview = {
            val demoAlpha = previewDemoAlpha
            val demoScale = previewDemoScale
            val demoXy = previewDemoXy
            previewDemoAlpha = false
            previewDemoScale = false
            previewDemoXy = false
            if (homeHandleReady) {
                val type = if (mIsInHome) EventType.HOME else EventType.NORMAL
                updateSettings()
                val setting = settingsFor(type)
                if (demoAlpha && !systemHandleHidden && !isHidden) {
                    val target = targetAlphaOf(type)
                    if (abs(mHomeHandle.alpha - target) < 0.02f) {
                        internalAlphaWrite = true
                        mHomeHandle.alpha = if (target > 0.5f) 0.15f else 0.85f
                        internalAlphaWrite = false
                    }
                }
                if (demoScale) {
                    if (abs(mHomeHandle.scaleX - setting.scaleX) < 0.02f) {
                        mHomeHandle.scaleX = if (setting.scaleX > 0.2f) setting.scaleX * 0.6f else 0.6f
                    }
                    if (abs(mHomeHandle.scaleY - setting.scaleY) < 0.02f) {
                        mHomeHandle.scaleY = if (setting.scaleY > 0.2f) setting.scaleY * 0.6f else 0.6f
                    }
                }
                if (demoXy) {
                    if (abs(mHomeHandle.translationX - setting.offsetX) < 1f) {
                        mHomeHandle.translationX = setting.offsetX + 48f
                    }
                    if (abs(mHomeHandle.translationY - setting.offsetY) < 1f) {
                        mHomeHandle.translationY = setting.offsetY - 28f
                    }
                }
                opacityHomeHandle(type)
                animateHomeHandleXYToNormal(type)
            }
        }

        var baseX = -1f
        var baseY = -1f

        // Cache Screen Height. IPC is expensive
        var screenRealHeight: Int
        var screenHeight: Int
        /** 主线程处理体；入参事件由调用方负责回收 */
        fun handleInputEvent(motionEvent: MotionEvent, fromRelay: Boolean) {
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
                return
            }

            if (disableHomeHandleMovement && motionEvent.actionMasked == MotionEvent.ACTION_MOVE) {
                // drop if disable home handle movement
                return
            }

            screenRealHeight = getScreenRealHeight(mContext!!)
            screenHeight = getScreenHeight(mContext!!)
            val isNavigationBarArea: Boolean =
                if (!isAboveU && screenRealHeight - screenHeight > 1) {
                    motionEvent.y > screenHeight
                } else {
                    // on U, look like the real height - orig bar height is better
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
                }
            }

            // 跟手闭环：DOWN -> PRESSED；MOVE -> 按开关跟随手指（行程 followMaxVal）；UP -> 回落基准态
            if (motionEvent.actionMasked == MotionEvent.ACTION_MOVE && motionTriggered) {
                cancelHomeHandleXYAnim()
                if (followEnabled && orientation == 0) {
                    // Turbo 跟手系数 1.0（1:1 完全跟手），普通模式 0.45；随广播刷新以支持运行中切换
                    val factorY = if (turboMode) 1.0f else 0.45f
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

            // ACTION_CANCEL 的两种来源必须区分：
            //  1) monitor 通道的 CANCEL：pilfer 抢占通知，手指仍在屏幕上，
            //     后续 MOVE/UP 由 relay 通道接管，保持 PRESSED 等待真实松手；
            //  2) relay 通道的 CANCEL：物理事件流真正结束，按松手处理。
            // 不再使用固定超时兜底，否则按住不动超过阈值会被提前松开。
            if ((motionEvent.actionMasked == MotionEvent.ACTION_UP
                        || motionEvent.actionMasked == MotionEvent.ACTION_CANCEL)
                && motionTriggered
            ) {
                if (motionEvent.actionMasked == MotionEvent.ACTION_CANCEL
                    && !fromRelay
                    && ChenInputEventDispatcher.isRelayConfirmed()
                ) {
                    // pilfer 抢占通知：手指仍在屏幕上，保持 PRESSED 等待 relay 通道的真实 UP
                } else {
                    releaseGesture()
                }
            }
        }

        fun onInputEvent(inputEvent: InputEvent, fromRelay: Boolean) {
            // inflateLayout 之前 mHomeHandle 尚未赋值，直接丢弃避免 lateinit 未初始化崩溃
            if (!homeHandleReady) return
            if (inputEvent !is MotionEvent) return
            // 仅过滤高频 MOVE；DOWN/UP/CANCEL 必须无条件投递，否则快速点击时松手信号可能丢失
            if (!motionTriggered && inputEvent.actionMasked == MotionEvent.ACTION_MOVE) return
            // dispatcher 的事件本就交付在主线程，直接处理，避免每个事件额外 obtain + post
            if (Looper.myLooper() == Looper.getMainLooper()) {
                handleInputEvent(inputEvent, fromRelay)
                return
            }
            val motionEvent = MotionEvent.obtain(inputEvent)
            val posted = mHandler?.post {
                try {
                    handleInputEvent(motionEvent, fromRelay)
                } finally {
                    motionEvent.recycle()
                }
            } ?: false
            // post 失败（Handler 为空 / Looper 正在退出）时 runnable 不会执行，需在此回收
            if (!posted) motionEvent.recycle()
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
                    mContext?.let { registerLiveSync(it) }

                    // MODIFIED: 只注册一次，避免多个 NavigationBarInflaterView 导致事件重复处理。
                    //  解锁广播与输入监听分别置位：dispatcher 首次初始化失败后，后续 inflate 仍能补注册输入监听。
                    if (!userPresentReceiverRegistered) {
                        val eventListener = object : BroadcastReceiver() {
                            override fun onReceive(p0: Context?, p1: Intent?) {
                                if (p1?.action == Intent.ACTION_USER_PRESENT) onUserPresent()
                            }
                        }

                        val eventFilter = IntentFilter(Intent.ACTION_USER_PRESENT)
                        mContext!!.registerReceiver(eventListener, eventFilter)
                        userPresentReceiverRegistered = true
                    }
                    if (!inputListenerRegistered && ChenInputEventDispatcher.isInited()) {
                        ChenInputEventDispatcher.registerInputEventListener(object : ChenInputEventListener {
                            override fun onInputEvent(inputEvent: InputEvent, fromRelay: Boolean) {
                                onInputEvent(inputEvent, fromRelay)
                            }
                        })
                        inputListenerRegistered = true
                        Log.w("Art_Chen", "ChenInputEventDispatcher registered!")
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
                    // 重新 inflate 后新 View 没有玻璃材质，需要重新下发
                    glassApplied = false
                    glassSurfaceEnabled = false
                    savedPaintAlpha = -1
                    glassEligible = true

                    if (Reflect.getIntField(chain.thisObject, "mNavBarMode") != 2) {
                        // Not supported. set mHomeHandle to stub view to prevent crash
                        mHomeHandle = TextView(mContext)
                        glassEligible = false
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

                    // Run async
                    mHandler?.post {
                        // MODIFIED: 按当前实际所处状态初始化，避免在桌面重建导航栏时仍用应用内参数
                        val initialType = if (mIsInHome) EventType.HOME else EventType.NORMAL
                        opacityHomeHandle(initialType)
                        animateHomeHandleXYToNormal(initialType)
                        applyHomeHandleGlass()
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

                    // 逐应用沉浸已下沉到 system_server 的 WindowState#getInsetsState，
                    // 这里不再改写全局 navigationBars inset，避免任何全局重排导致占位抖动。
                    if (isTurboMode) {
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

        // MODIFIED: OS4 的 NavigationHandle 自身没有任何模糊绘制路径，透明度只能由 View alpha 表达。
        //  系统会在 reEvaluate / updateHomeHandleTransparent 中反复把 alpha 写回 1.0，
        //  这里挂到 alpha 的唯一写入口 NavigationHandle.setAlpha：
        //  系统写入值 × 模块透明度系数，既保留系统的隐藏(0)/显示过渡，又不覆盖模块透明度。
        val navHandleCls = Reflect.loadClassOrNull(
            "com.android.systemui.navigationbar.gestural.NavigationHandle"
        )
        if (navHandleCls == null) {
            Log.w("Art_Chen", "[HH] NavigationHandle not found, transparency hook skipped")
        } else {
            runCatching {
                val setAlpha = Reflect.findMethod(
                    navHandleCls, "setAlpha",
                    parameterTypes = arrayOf(Float::class.javaPrimitiveType!!)
                )
                setAlpha.intercept { chain ->
                    val value = chain.args[0] as Float
                    if (internalAlphaWrite) return@intercept chain.proceed()
                    if (value <= 0f) {
                        systemHandleHidden = true
                    } else if (value >= 1f) {
                        systemHandleHidden = false
                    }
                    chain.proceed(arrayOf<Any?>(value * moduleAlpha))
                }
            }.onFailure { Log.w("Art_Chen", "[HH] hook NavigationHandle.setAlpha failed: $it") }

            // 系统 setDarkIntensity 会重写 mPaint 颜色/alpha，玻璃开启时需保持淡色底
            runCatching {
                Reflect.findMethod(
                    navHandleCls, "setDarkIntensity",
                    parameterTypes = arrayOf(Float::class.javaPrimitiveType!!)
                ).intercept { chain ->
                    val result = chain.proceed()
                    // 明暗程度连续作用于光边透明度，避免切换瞬间跳变
                    val dark = (chain.args.getOrNull(0) as? Float ?: 0f).coerceIn(0f, 1f)
                    if (abs(dark - glassDarkIntensity) > 0.05f) {
                        glassDarkIntensity = dark
                        clearGlassGradients()
                        if (glassApplied && homeHandleReady) mHomeHandle.invalidate()
                    }
                    if (glassApplied && homeHandleReady) {
                        runCatching {
                            (Reflect.getObjectField(mHomeHandle, "mPaint") as? Paint)?.alpha =
                                GLASS_TINT_ALPHA
                        }
                    }
                    result
                }
            }.onFailure {
                Log.w("Art_Chen", "[HH] hook NavigationHandle.setDarkIntensity failed: $it")
            }

            // 官方光边 API 以 View 矩形为路径，而药丸在全宽 View 内居中，
            // 故在 onDraw 后按药丸路径叠加镜面/柔光/厚度层
            runCatching {
                val onDraw = navHandleCls.declaredMethods.firstOrNull {
                    it.name == "onDraw" &&
                        it.parameterTypes.contentEquals(arrayOf<Class<*>>(Canvas::class.java))
                } ?: error("NavigationHandle#onDraw(Canvas) not found")
                pillRectField = Reflect.findField(navHandleCls, "mLastPillRect")
                pillRadiusField = Reflect.findField(navHandleCls, "mLastPillRadius")
                onDraw.isAccessible = true
                onDraw.intercept { chain ->
                    val result = chain.proceed()
                    if (glassSurfaceEnabled) {
                        val self = chain.thisObject
                        val canvas = chain.args.getOrNull(0) as? Canvas
                        if (self is View && canvas != null && self.alpha > 0f) {
                            runCatching { drawGlassSurface(canvas, self) }
                        }
                    }
                    result
                }
            }.onFailure { Log.w("Art_Chen", "[HH] hook NavigationHandle.onDraw failed: $it") }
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
                    // 系统解除隐藏时重放当前状态，恢复缩放/位移参数
                    if (wasHidden && !hidden) {
                        runCatching {
                            if (!isHidden) {
                                opacityHomeHandle(if (mIsInHome) EventType.HOME else EventType.NORMAL)
                                animateHomeHandleXYToNormal(
                                    if (mIsInHome) EventType.HOME else EventType.NORMAL
                                )
                            }
                        }.onFailure {
                            Log.w("Art_Chen", "[HH] restore after computeShouldHide failed: $it")
                        }
                    }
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
        val horizontal = context.resources?.configuration?.orientation == 1
        val index = if (horizontal) 0 else 1
        sRealSizes[index]?.let { return it.y }
        return runCatching {
            val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            @Suppress("DEPRECATION")
            val display = windowManager.defaultDisplay
            val point = Point()
            @Suppress("DEPRECATION")
            display.getRealSize(point)
            sRealSizes[index] = point
            point.y
        }.getOrDefault(0)
    }


    private fun extractButton(str: String): String {
        return if (!str.contains("[")) str else str.substring(0, str.indexOf("["))
    }

}