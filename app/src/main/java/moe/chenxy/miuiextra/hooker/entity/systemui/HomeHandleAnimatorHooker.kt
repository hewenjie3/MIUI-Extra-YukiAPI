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
import androidx.core.graphics.green
import androidx.core.graphics.red
import com.highcapable.yukihookapi.hook.entity.YukiBaseHooker
import com.highcapable.yukihookapi.hook.factory.constructor
import com.highcapable.yukihookapi.hook.factory.method
import com.highcapable.yukihookapi.hook.factory.toClassOrNull
import com.highcapable.yukihookapi.hook.type.android.AttributeSetClass
import com.highcapable.yukihookapi.hook.type.android.ContextClass
import com.highcapable.yukihookapi.hook.type.android.LayoutInflaterClass
import com.highcapable.yukihookapi.hook.type.android.ViewGroupClass
import com.highcapable.yukihookapi.hook.type.java.FloatType
import com.highcapable.yukihookapi.hook.type.java.IntType
import com.highcapable.yukihookapi.hook.type.java.StringClass
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedHelpers
import moe.chenxy.miuiextra.BuildConfig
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


object HomeHandleAnimatorHooker : YukiBaseHooker() {
    private val mainPrefs = XSharedPreferences(BuildConfig.APPLICATION_ID, "chen_main_settings")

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

    // 玻璃色调预设（RGB，用于给柔和玻璃染色，索引 0-4 与设置页色块对应）
    private val GLASS_TINT_PRESETS = intArrayOf(
        0xFFFFFF, // 纯白
        0xBFD8FF, // 冷蓝
        0xBFF6F0, // 冰青
        0xFFE6BF, // 暖金
        0xE3C9FF, // 浅紫
    )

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
    override fun onHook() {
        val isAboveU = ChenUtils.isAboveAndroidVersion(ChenUtils.Companion.AndroidVersion.U)
        var mContext: Context? = null
        var mHandler: Handler? = null

        lateinit var mHomeHandle: View

        var mHomeHandleId: Int = -1
        var barHeight = 0
        var origBarHeight = 0
        var yOffset = 0f
        var mLightColor = -1
        var mDarkColor = -1
        var orientation = 0
        var mNavigationHandle : Any? = null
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
        // 色调预设索引（0-4）
        var glassTintIndex = 0
        var glassApplied = false
        var homeHandleReady = false
        var origPaintAlpha = -1
        var origPaintColor = -1
        // 参数变化标记：置 true 后 onDraw 下一帧重建渐变
        var glassDirty = false
        var glassLiveSyncRegistered = false

        /** 从 XSharedPreferences 读取全部玻璃参数 */
        fun readGlassPrefs() {
            useGlass = mainPrefs.getBoolean("chen_home_handle_glass", false)
            glassFillAlpha = mainPrefs.getInt("chen_glass_fill_alpha", 20).coerceIn(0, 100)
            glassBlurSmall = mainPrefs.getInt("chen_glass_blur_small", 18).coerceIn(0, 60)
            glassBlurBig = mainPrefs.getInt("chen_glass_blur_big", 76).coerceIn(0, 240)
            glassEdgeStrength = mainPrefs.getInt("chen_glass_edge", 75).coerceIn(0, 100)
            glassSheenStrength = mainPrefs.getInt("chen_glass_sheen", 55).coerceIn(0, 100)
            glassTopLight = mainPrefs.getInt("chen_glass_top_light", 90).coerceIn(0, 100)
            glassBottomDark = mainPrefs.getInt("chen_glass_bottom_dark", 30).coerceIn(0, 100)
            glassTintIndex =
                mainPrefs.getInt("chen_glass_tint", 0).coerceIn(0, GLASS_TINT_PRESETS.size - 1)
        }

        /** 当前色调 RGB（不含 alpha） */
        fun tintRgb(): Int =
            GLASS_TINT_PRESETS[glassTintIndex.coerceIn(0, GLASS_TINT_PRESETS.size - 1)] and 0x00FFFFFF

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
                    val paint = XposedHelpers.getObjectField(mHomeHandle, "mPaint") as? Paint
                    if (paint != null) {
                        if (origPaintAlpha < 0) origPaintAlpha = paint.alpha
                        if (origPaintColor < 0) origPaintColor = paint.color
                        // 保留系统按当前底色算出的自适应颜色，只压低不透明度，
                        // 这样白底应用里药丸会呈现浅灰玻璃、深底应用里呈现白色玻璃，都清晰可见。
                        paint.alpha = glassFillAlpha * 255 / 100
                    }
                    glassDirty = true
                    glassApplied = true
                    runCatching { mHomeHandle.invalidate() }
                    Log.w(
                        "Art_Chen",
                        "[HH] glass applied small=$small big=$big fillAlpha=$glassFillAlpha " +
                            "edge=$glassEdgeStrength sheen=$glassSheenStrength top=$glassTopLight " +
                            "bottom=$glassBottomDark tint=$glassTintIndex " +
                            "size=${mHomeHandle.width}x${mHomeHandle.height}"
                    )
                } else if (glassApplied) {
                    mHomeHandle.setMiViewBlurModeCompat(0)
                    mHomeHandle.clearMiBackgroundBlendColorCompat()
                    mHomeHandle.setMiGlassCompat(EMPTY_GLASS_PARAMS)
                    mHomeHandle.setMiViewMaterialTypeCompat(0)
                    val paint = XposedHelpers.getObjectField(mHomeHandle, "mPaint") as? Paint
                    if (paint != null) {
                        if (origPaintColor >= 0) paint.color = origPaintColor
                        if (origPaintAlpha >= 0) paint.alpha = origPaintAlpha
                    }
                    glassApplied = false
                    Log.w("Art_Chen", "[HH] glass material cleared")
                }
            }.onFailure { Log.w("Art_Chen", "[HH] applyGlassStyle failed: $it") }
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
                        glassTintIndex = PrefsLiveSync.decodeInt(
                            map["chen_glass_tint"], glassTintIndex
                        ).coerceIn(0, GLASS_TINT_PRESETS.size - 1)
                        // 强制重建渐变并重新下发材质参数；
                        // 仅在开启状态下重置 glassApplied 以触发重设，关闭时保留以便走清理分支。
                        glassDirty = true
                        if (useGlass) glassApplied = false
                        applyGlassStyle()
                        if (homeHandleReady) {
                            runCatching { mHomeHandle.invalidate() }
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

        fun updateSettings(force: Boolean = false) {
            if (force || mainPrefs.hasFileChanged()) {
                mainPrefs.reload()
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
            if (mainPrefs.getBoolean("chen_home_handle_anim_turbo_mode", false)) {
                // MODIFIED: 原公式 barHeight - origBarHeight + origBarHeight/2 依赖翻倍后的
                //  窗口高度；窗口高度计算改为按跟手行程动态扩展后，改用等价值
                //  origBarHeight * 1.5（原 60*2-60+30=90 == 60*1.5）保持缩放中心不变
                mHomeHandle.pivotY = origBarHeight * 1.5f
            }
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

        fun setDarkIntensity(f: Float) {
            if (mNavigationHandle != null) {
                XposedHelpers.callMethod(mNavigationHandle, "setDarkIntensity", f)
            }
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

            if (mDarkColor != -1 && mLightColor != -1 && mDarkColor != 0xee) {
                // Reset Color Alpha by orig color
                mDarkColor = Color.argb(0xee, mDarkColor.red, mDarkColor.green, mDarkColor.blue)
                mLightColor = Color.argb(0xdd, mLightColor.red, mLightColor.green, mLightColor.blue)
            }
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
        }
        fun enterHome() {
            // Opacity after current motion released
            Log.w("Art_Chen", "[HH] enterHome motionTriggered=$motionTriggered -> HOME")
            if (!motionTriggered) {
                opacityHomeHandle(EventType.HOME)
                animateHomeHandleXYToNormal(EventType.HOME)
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
                            val offsetNeeded = -(baseY - motionEvent.y) * factorY + yOffset
                            mHomeHandle.translationY = offsetNeeded.coerceIn(-followMaxVal, followMaxVal)
                            mHomeHandle.translationX = (-(baseX - motionEvent.x) * factorX)
                                .coerceIn(-followMaxVal, followMaxVal)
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
        "com.android.systemui.navigationbar.views.NavigationBarInflaterView".toClassOrNull()?.apply {
            if (!isAboveU) {
                method {
                    name = "createView"
                    param(StringClass, ViewGroupClass, LayoutInflaterClass)
                }.hook {
                    after {
                        val str = this.args[0] as String
                        if ("home_handle" == extractButton(str)) {
                            mHomeHandleId = (this.result as View).id
                        }
                    }
                }
            }

            constructor {
                param(ContextClass, AttributeSetClass)
            }.hook {
                after {
                    // 该 Hook 在 SystemUI 启动构造 NavigationBarInflaterView 时执行，
                    // 一旦抛异常会导致 SystemUI 启动崩溃循环（表现为间歇性熄屏回锁屏），故整体容错。
                    try {
                    mContext = this.args[0] as Context
                    mHandler = Handler(Looper.getMainLooper())

                    appClassLoader?.let { runCatching { ChenInputEventDispatcher.init(mContext!!, it) } }
                    updateSettings(true)
                    mContext?.let { registerGlassLiveSync(it) }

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
                    } catch (t: Throwable) {
                        Log.e("Art_Chen", "[HomeHandleAnimatorHooker] NavigationBarInflaterView ctor hook failed: $t")
                    }
                }
            }

            method {
                name = "inflateLayout"
                param(StringClass)
            }.hook {
                after {
                  // MODIFIED: 容错包裹，避免 inflate 阶段异常拖垮 SystemUI
                  try {
                    // init home handle status
                    val mHorizontal =
                        XposedHelpers.getObjectField(this.instance, "mHorizontal") as FrameLayout
                    if (isAboveU && mHomeHandleId == -1) {
                        mHomeHandleId =
                            appResources!!.getIdentifier("home_handle", "id", appContext?.packageName)
                    }

                    mHomeHandle = mHorizontal.findViewById(mHomeHandleId)

                    if (XposedHelpers.getIntField(this.instance, "mNavBarMode") != 2) {
                        // Not supported. set mHomeHandle to stub view to prevent crash
                        mHomeHandle = TextView(mContext)
                        Toast.makeText(mContext, "MIUI Extra: Please disable Home Handle Anim on Virtual Key Mode !! * 3", Toast.LENGTH_LONG).show()
                    }
                    homeHandleReady = true

                    // Let's Animate to our preset value
                    mainPrefs.reload()
                    normalSettings = getSetting(EventType.NORMAL)
                    pressedSettings = getSetting(EventType.PRESSED)
                    onHomeSettings = getSetting(EventType.HOME)
                    useGlass = mainPrefs.getBoolean("chen_home_handle_glass", false)
                    glassApplied = false

                    // Run async
                    mHandler?.post {
                        applyGlassStyle()
                        opacityHomeHandle(EventType.NORMAL)
                        animateHomeHandleXYToNormal(EventType.NORMAL)
                        animateZoomTo(normalSettings.scaleX, normalSettings.scaleY, normalSettings.scaleAnimDuration)
                    }
                  } catch (t: Throwable) {
                      Log.e("Art_Chen", "[HomeHandleAnimatorHooker] inflateLayout hook failed: $t")
                  }
                }
            }
        }

        // MODIFIED: HyperOS4(Android17) NavigationBar 迁至 navigationbar.views 子包；
        //  getBarLayoutParamsForRotation / repositionNavigationBar / setWindowState 与 mNavBarMode /
        //  mShowOrientedHandleForImmersiveMode 字段均保持不变
        "com.android.systemui.navigationbar.views.NavigationBar".toClassOrNull()?.apply {
            method {
                name = "getBarLayoutParamsForRotation"
                param(IntType)
            }.hook {
                after {
                  // 容错包裹
                  try {
                    val orientationFor = this.args[0] as Int
                    val isTurboMode =
                        mainPrefs.getBoolean("chen_home_handle_anim_turbo_mode", false)

                    val lp = this.result as WindowManager.LayoutParams
                    if (XposedHelpers.getIntField(this.instance, "mNavBarMode") != 2) {
                        if (origBarHeight > 0) {
                            lp.height = origBarHeight
                        }
                        return@after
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
                        val followEnabledNow =
                            mainPrefs.getBoolean("home_handle_follow_enabled", true)
                        val followMaxNow = mainPrefs.getInt("home_handle_follow_max", 160)
                        val extra = when {
                            isTurboMode && followEnabledNow -> maxOf(origBarHeight, followMaxNow)
                            isTurboMode -> origBarHeight
                            followEnabledNow -> followMaxNow
                            else -> 0
                        }
                        lp.height = origBarHeight + extra
                    }

                    lateinit var inset: Insets
                    lateinit var insets: Array<Insets>
                    lateinit var insetsProviderArr: Array<*>
                    lateinit var insetsProviderOverride: Any
                    if (!isAboveU) {
                        insets =
                            XposedHelpers.getObjectField(
                                lp,
                                "providedInternalInsets"
                            ) as Array<Insets>

                        inset = insets[1]
                    } else {
                        // is U
                        insetsProviderArr = XposedHelpers.getObjectField(lp, "providedInsets") as Array<*>
                        insetsProviderOverride = insetsProviderArr[0]!!
                        inset = XposedHelpers.callMethod(insetsProviderOverride, "getInsetsSize") as Insets
                    }

                    if (mainPrefs.getBoolean(
                            "chen_home_handle_no_space",
                            false
                        ) && orientationFor == 0
                    ) {
                        inset = if (isAboveU) {
                            Insets.of(inset.left, 0, inset.right, 0)
                        } else {
                            Insets.of(inset.left, lp.height, inset.right, 0)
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
                        XposedHelpers.setObjectField(lp, "providedInternalInsets", insets)
                    } else {
                        XposedHelpers.callMethod(insetsProviderOverride, "setInsetsSize", inset)
                        XposedHelpers.setObjectField(lp, "providedInsets", insetsProviderArr)
                    }
                    screenHeight = getScreenHeight(mContext!!)
                    screenRealHeight = getScreenRealHeight(mContext!!)
                  } catch (t: Throwable) {
                      Log.e("Art_Chen", "[HomeHandleAnimatorHooker] getBarLayoutParamsForRotation hook failed: $t")
                  }
                }
            }

            method {
                name = "repositionNavigationBar"
                param(IntType)
            }.hook {
                before {
                    orientation = this.args[0] as Int
                }
            }
        }

        val activityChangedNotify =
            if (!ChenUtils.isAboveAndroidVersion(ChenUtils.Companion.AndroidVersion.U)) {
                "com.miui.systemui.util.MiuiActivityUtil".toClass().method {
                    name = "notifyListeners"
                }
            } else {
                // on U
                "com.miui.systemui.functions.MiuiTopActivityObserver".toClass().method {
                    name = "onTaskMovedToFront"
                    paramCount = 1
                }
            }

        var mLastTopActivity: ComponentName? = null
        var mLastInSmallWindow = false
        activityChangedNotify.hook {
            after {
              // 容错包裹，避免顶栏切换回调异常拖垮 SystemUI
              try {
                if (topActivityObserver == null) topActivityObserver = this.instance

                val currentTopActivity = queryTopActivity(this.instance) ?: return@after

                val mInSmallWindow = XposedHelpers.getBooleanField(this.instance, "mInSmallWindow")

                if (mLastInSmallWindow == mInSmallWindow && mLastTopActivity == currentTopActivity) return@after
                mLastInSmallWindow = mInSmallWindow
                mLastTopActivity = currentTopActivity

                val intent = Intent("chen.action.top_activity.switched")
                intent.`package`= "com.miui.home"
                val mUtilsContext =
                    XposedHelpers.getObjectField(this.instance, "mContext") as Context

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
            }
        }

        "com.android.systemui.navigationbar.gestural.NavigationHandle".toClass().method {
            name = "setDarkIntensity"
            param(FloatType)
        }.hook {
            before {
              // 容错包裹
              try {
                if (mDarkColor == -1) {
                    mDarkColor = XposedHelpers.getIntField(this.instance, "mDarkColor")
                    mLightColor = XposedHelpers.getIntField(this.instance, "mLightColor")
                    mNavigationHandle = this.instance
                } else {
                    XposedHelpers.setIntField(this.instance, "mDarkColor", mDarkColor)
                    XposedHelpers.setIntField(this.instance, "mLightColor", mLightColor)
                }
              } catch (t: Throwable) {
                  Log.e("Art_Chen", "[HomeHandleAnimatorHooker] setDarkIntensity hook failed: $t")
              }
            }
            after {
              // 系统会根据当前应用底色重设药丸颜色；柔光玻璃开启时只压低不透明度，
              // 保留自适应颜色，保证白底/深底应用里都清晰可见。
              if (glassApplied) {
                  runCatching {
                      val paint = XposedHelpers.getObjectField(this.instance, "mPaint") as? Paint
                      if (paint != null) {
                          paint.alpha = glassFillAlpha * 255 / 100
                      }
                  }
              }
            }
        }

        // 柔光玻璃叠加层：只画边缘倒角与顶部镜面高光，主体交给系统自适应颜色填充，
        // 避免出现左右不对称的渐变。Paint / RectF 复用避免每帧分配。
        val glassEdgePaint = Paint(Paint.ANTI_ALIAS_FLAG)
        val glassHiPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        val glassEdgeRect = RectF()
        val glassInnerRect = RectF()
        var glassCacheKey = 0L

        "com.android.systemui.navigationbar.gestural.NavigationHandle".toClass().method {
            name = "onDraw"
            paramCount = 1
        }.hook {
            after {
                if (!useGlass) return@after
                val canvas = this.args.getOrNull(0) as? Canvas ?: return@after
                runCatching {
                    val rect = XposedHelpers.getObjectField(this.instance, "mLastPillRect") as? RectF
                        ?: return@runCatching
                    val radius = XposedHelpers.getFloatField(this.instance, "mLastPillRadius")
                    val w = rect.width()
                    val h = rect.height()
                    if (w <= 0f || h <= 0f) return@runCatching

                    val stroke = (mHomeHandle.resources.displayMetrics.density * 0.9f).coerceAtLeast(1f)
                    val inset = stroke / 2f
                    // 药丸位置或尺寸变化时重建三段渐变
                    var key = 17L
                    key = key * 31 + (rect.left * 4).toLong()
                    key = key * 31 + (rect.top * 4).toLong()
                    key = key * 31 + (w * 4).toLong()
                    key = key * 31 + (h * 4).toLong()
                    if (glassCacheKey != key || glassDirty) {
                        glassCacheKey = key
                        glassDirty = false
                        val tint = tintRgb()
                        val edgeA = (glassEdgeStrength * 255 / 100).coerceIn(0, 255)
                        val topRimA = (edgeA * (glassTopLight / 100f)).toInt().coerceIn(0, 255)
                        val bottomRimA = (edgeA * (glassBottomDark / 100f)).toInt().coerceIn(0, 255)
                        val specularA = (glassSheenStrength * 255 / 100).coerceIn(0, 255)
                        // 棱边：竖向渐变（上沿亮、下沿暗），左右完全对称，杜绝横向渐变
                        glassEdgePaint.shader = LinearGradient(
                            rect.left, rect.top, rect.left, rect.bottom,
                            intArrayOf(
                                (topRimA shl 24) or 0xFFFFFF,
                                0x00FFFFFF,
                                (bottomRimA shl 24),
                            ),
                            floatArrayOf(0f, 0.55f, 1f),
                            Shader.TileMode.CLAMP
                        )
                        // 顶部镜面高光带：竖向、左右对称，用色调染色
                        glassHiPaint.shader = LinearGradient(
                            rect.left, rect.top, rect.left, rect.top + h * 0.55f,
                            intArrayOf(
                                (specularA shl 24) or tint,
                                0x00FFFFFF,
                            ),
                            floatArrayOf(0f, 1f),
                            Shader.TileMode.CLAMP
                        )
                    }

                    // 棱角描边（外圈内收半个描边宽，避免超出药丸边界）
                    glassEdgeRect.set(
                        rect.left + inset, rect.top + inset,
                        rect.right - inset, rect.bottom - inset
                    )
                    glassEdgePaint.style = Paint.Style.STROKE
                    glassEdgePaint.strokeWidth = stroke
                    canvas.drawRoundRect(glassEdgeRect, radius, radius, glassEdgePaint)

                    // 顶部折射高光带（药丸太薄时跳过，避免糊成一条实线）
                    if (h > stroke * 3f) {
                        val ip = stroke * 1.4f
                        glassInnerRect.set(
                            glassEdgeRect.left + ip, glassEdgeRect.top + ip,
                            glassEdgeRect.right - ip, glassEdgeRect.bottom - ip
                        )
                        glassHiPaint.style = Paint.Style.STROKE
                        glassHiPaint.strokeWidth = stroke
                        canvas.drawRoundRect(glassInnerRect, radius, radius, glassHiPaint)
                    }
                }
            }
        }

        // MODIFIED: 沉浸态（全屏，如播放软件横屏全屏）自动隐藏小白条。
        //  原实现被旧开关 home_handle_wa_no_space_not_hide 门控，而新版设置界面未暴露该开关，
        //  实际上永远不可用，导致「全屏横屏播放视频时小白条不自动隐藏、需手动上滑」。
        //  现改为：开启沉浸手势栏 (chen_home_handle_no_space) 或显式开关时启用；
        //  并且直接设置 alpha（而非 opacityTo）以避免动画监听器被清除导致后续动画失效。
        if (mainPrefs.getBoolean("home_handle_wa_no_space_not_hide", false)
            || mainPrefs.getBoolean("chen_home_handle_no_space", false)
        ) {
            "com.android.systemui.navigationbar.views.NavigationBar".toClassOrNull()?.method {
                name("setWindowState")
                param(IntType, IntType, IntType)
            }?.hook {
                after {
                    // 容错：该回调可能在 inflateLayout 之前触发，此时 mHomeHandle 尚未初始化
                    runCatching {
                        isHidden = XposedHelpers.getBooleanField(
                            this.instance,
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
                            opacityHomeHandle(EventType.NORMAL)
                        }
                    }.onFailure { Log.w("Art_Chen", "[HH] immersive setWindowState hook error: $it") }
                }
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
            }
            // 系统由隐藏恢复显示：重新应用模块自定义透明度，
            //  避免恢复后停留在系统 alpha(1.0)，直到下一次事件才同步（透明度跳变）
            if (!hidden && wasHidden) {
                runCatching {
                    if (!isHidden) opacityHomeHandle(if (mIsInHome) EventType.HOME else EventType.NORMAL)
                }.onFailure { Log.w("Art_Chen", "[HH] restore opacity after unhide failed: $it") }
            }
        }

        val visCtrlCls = "com.android.systemui.navigationbar.HomeHandleVisibilityController".toClassOrNull()
        if (visCtrlCls == null) {
            Log.w("Art_Chen", "[HH] HomeHandleVisibilityController not found, skip hide-state sync")
        } else {
            runCatching {
                visCtrlCls.apply {
                    method { name = "computeShouldHide"; paramCount = 0 }.hook {
                        after { systemHandleHidden = (this.result as? Boolean) ?: false }
                    }
                    method { name = "setViewAlphaImmediate"; param(FloatType) }.hook {
                        after { onSystemHandleAlpha(this.args[0] as Float) }
                    }
                }
                hideStateSynced = true
            }.onFailure { Log.w("Art_Chen", "[HH] hook HomeHandleVisibilityController failed: $it") }
        }

        if (mainPrefs.getBoolean("chen_home_handle_no_space", false)) {
            val statusBarCls = "com.android.systemui.statusbar.phone.PhoneStatusBarTransitions".toClass()
            // HyperOS4(Android17) 已移除 BarTransitions（PhoneStatusBarTransitions 仍在），取不到时静默跳过
            "com.android.systemui.statusbar.phone.BarTransitions".toClassOrNull()?.apply {
                method {
                    name = "applyModeBackground"
                    paramCount = 2
                }.hook {
                    before {
                        // ignored status bar transition
                        if (statusBarCls.isInstance(this.instance)) return@before

                        val mode = this.args[0]
                        when (mode) {
                            1, 2, 3, 4 -> this.args[0] = 0
                        }
                    }
                }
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
            val state = XposedHelpers.getObjectField(observer, "mState")
            XposedHelpers.getObjectField(state, "topActivity") as ComponentName
        }.getOrNull() ?: runCatching {
            XposedHelpers.getObjectField(observer, "mTopActivity") as ComponentName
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