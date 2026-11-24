package moe.chenxy.miuiextra.hooker.systemui

import android.annotation.SuppressLint
import android.animation.ValueAnimator
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.animation.PathInterpolator
import android.widget.SeekBar
import moe.chenxy.miuiextra.xposed.Reflect
import moe.chenxy.miuiextra.xposed.XposedRuntime
import moe.chenxy.miuiextra.xposed.intercept
import moe.chenxy.miuiextra.data.prefs.PrefsLiveSync
import java.util.WeakHashMap
import kotlin.math.absoluteValue

/**
 * 音量面板动效 Hook —— HyperOS4 原生 SystemUI 架构适配版。
 *
 * 动效方向来源分两路：
 * - 正常加减：hook onStateChangedH，用 State 中的权威 level 与上一级别比较判向；
 * - 已在最大/最小继续按键（level 不变）：hook performKeyAnimFromVolumeChange，
 *   以其 isMax/isMin 判向，并抑制官方 SliderKeyAnim 回弹，改为播放本动效。
 *
 * 配置读取策略（保证「重启手机 / 重启 SystemUI / 运行中修改」三类场景一致生效）：
 * 1. Hook 安装时读取一次配置作为初值；
 * 2. 接收 App 写入配置后广播的全量键值，运行中修改零延迟生效。
 *
 * 开关关闭时不施加任何变换，音量面板保持官方原生样式。
 *
 * @author Chen
 * @since 2026-10-23
 */
object ChenVolumePanelAnimator {

    /** 音量面板插件 ClassLoader，由 SystemUIPluginHook 捕获后注入 */
    var classLoader: ClassLoader? = null

    private const val TAG = "Art_Chen"
    private const val PREFS_NAME = "chen_main_settings"
    private const val KEY_ENABLE = "use_chen_volume_animation"
    private const val KEY_EFFECT = "chen_volume_animation_effect"

    /** 步进音量震动开关（音量键一档一档 / 滑块拖动） */
    private const val KEY_STEP_HAPTIC = "chen_volume_step_haptic"

    /** 步进震动复用长按音量键的官方触感（MIUI haptic 效果 MIUI_MESH_NORMAL = 0x10000006） */
    private const val EFFECT_STEP_HAPTIC = 268435462

    /** 滑块拖动两次步进震动的最小间隔，避免快速滑动时连续震动 */
    private const val MIN_STEP_HAPTIC_INTERVAL_MS = 40L

    private const val SHIFT_ONLY = 0
    private const val STRETCH = 1
    private const val SCALE = 2

    @Volatile
    private var animOn = false

    @Volatile
    private var effectMode = SHIFT_ONLY

    @Volatile
    private var stepHapticOn = false

    /** 配置同步接收器是否已注册（首次拿到控制器实例后注册） */
    @Volatile
    private var liveSyncRegistered = false

    /** 上下文未就绪的告警只打一次，避免拖动时刷屏 */
    private var liveSyncCtxWarned = false

    /** 每个 VolumePanelViewController 实例上一次的权威音量级别（来自 State），用于推导动效方向 */
    private val lastLevels = WeakHashMap<Any, Int>()

    /** 滑块拖动时每个 VolumeSeekBarChangeListener 上次触发的音量级别（判定「一级」变化用） */
    private val lastSliderLevels = WeakHashMap<Any, Int>()

    /** 滑块拖动上次步进震动的时刻（节流用） */
    private var lastSliderHapticAt = 0L

    private var animator: ValueAnimator? = null
    private var shift = 25f

    /** VolumeUtil.performHapticFeedback(Handler, View, int)，步进触感热路径缓存 */
    private var volumeHapticMethod: java.lang.reflect.Method? = null

    /** 滑块监听器的 mColumn 字段与 VolumeColumn#getTracking，拖动热路径缓存 */
    private var columnField: java.lang.reflect.Field? = null
    private var trackingMethod: java.lang.reflect.Method? = null

    fun onHook() {
        loadPrefs()
        // 提前解析官方震动入口，避免每档音量震动都做 Class.forName + 方法匹配
        runCatching {
            val util = Reflect.loadClass(
                "com.android.systemui.miui.volume.VolumeUtil", classLoader
            )
            volumeHapticMethod = Reflect.findMethod(util, "performHapticFeedback", paramCount = 3)
        }.onFailure { Log.w(TAG, "[VolumeHaptic] resolve VolumeUtil failed", it) }

        // 正常加减的方向由级别变化推导：performKeyAnimFromVolumeChange 的参数是「是否到达最大/最小」，
        // 正常步进时两者都为 false，无法判向；控制器仅在 levelChanged 时回调 onStateChanged。
        val controller = Reflect.loadClass(
            "com.android.systemui.miui.volume.VolumePanelViewController", classLoader
        )
        runCatching {
            val method = Reflect.findMethod(controller, "onStateChangedH", paramCount = 1)
            method.intercept { chain ->
                val result = chain.proceed()
                runCatching { ensureLiveSync(chain.thisObject) }
                runCatching { handleLevelChanged(chain.thisObject, chain.args.getOrNull(0)) }
                result
            }
        }.onFailure { Log.w(TAG, "[VolumeAnim] hook onStateChangedH failed", it) }

        // 已在最大/最小继续按键时 level 不变，onStateChangedH 不会回调；
        // 官方该路径只做 SliderKeyAnim 回弹，这里改为播放本动效并抑制官方回弹：
        // isMax → 向上，isMin → 向下（只有到达边界时才会以 showUI=true 调用本方法）。
        runCatching {
            val method = Reflect.findMethod(controller, "performKeyAnimFromVolumeChange", paramCount = 3)
            method.intercept { chain ->
                runCatching { ensureLiveSync(chain.thisObject) }
                val showUI = chain.args.getOrNull(0) as? Boolean ?: false
                val isMax = chain.args.getOrNull(1) as? Boolean ?: false
                val isMin = chain.args.getOrNull(2) as? Boolean ?: false
                if (!showUI || (!isMax && !isMin)) return@intercept chain.proceed()
                if (!animOn) return@intercept chain.proceed()
                val view = Reflect.getObjectField(chain.thisObject, "mVolumeView") as? View
                    ?: return@intercept chain.proceed()
                if (!view.isShown) return@intercept chain.proceed()
                animate(view, isMax)
                null
            }
        }.onFailure { Log.w(TAG, "[VolumeAnim] hook performKeyAnimFromVolumeChange failed", it) }

        // 步进音量震动反馈：官方仅在「长按 / 到达边界」时震动，开关开启后为一档一档调整补上震动。
        // 音量键路径：performHapticFeedBack(isLongPress, isMax, isMin) 仅在「非长按且非边界」时官方不震。
        runCatching {
            val method = Reflect.findMethod(controller, "performHapticFeedBack", paramCount = 3)
            method.intercept { chain ->
                val result = chain.proceed()
                runCatching {
                    if (!stepHapticOn) return@runCatching
                    val isLongPress = chain.args.getOrNull(0) as? Boolean ?: return@runCatching
                    val isMax = chain.args.getOrNull(1) as? Boolean ?: return@runCatching
                    val isMin = chain.args.getOrNull(2) as? Boolean ?: return@runCatching
                    // 长按 / 到达边界时官方已震动，避免重复触发
                    if (isLongPress || isMax || isMin) return@runCatching
                    fireKeyStepHaptic(chain.thisObject)
                }
                result
            }
        }.onFailure { Log.w(TAG, "[VolumeHaptic] hook performHapticFeedBack failed", it) }

        // 滑块拖动路径：onProgressChanged 官方只在到达边界时震动，开关开启后按「一级」变化补震。
        runCatching {
            val listenerClass = Reflect.loadClass(
                "com.android.systemui.miui.volume.VolumePanelViewController\$VolumeSeekBarChangeListener",
                classLoader
            )
            val method = Reflect.findMethod(listenerClass, "onProgressChanged", paramCount = 3)
            method.intercept { chain ->
                val result = chain.proceed()
                runCatching {
                    if (!stepHapticOn) return@runCatching
                    val seekBar = chain.args.getOrNull(0) as? SeekBar ?: return@runCatching
                    val progress = chain.args.getOrNull(1) as? Int ?: return@runCatching
                    val fromUser = chain.args.getOrNull(2) as? Boolean ?: false
                    // 仅用户拖动时触发，过滤面板回写 progress 造成的回调
                    if (!fromUser) return@runCatching
                    // 边界由官方震动，跳过
                    if (progress <= seekBar.min || progress >= seekBar.max) return@runCatching
                    val instance = chain.thisObject ?: return@runCatching
                    // 拖动热路径（60~120Hz）：Field/Method 首次解析后缓存，避免每帧扫反射
                    val field = columnField
                        ?: Reflect.findField(instance.javaClass, "mColumn").also { columnField = it }
                    val column = field.get(instance) ?: return@runCatching
                    val tracking = runCatching {
                        val method = trackingMethod
                            ?: Reflect.findMethod(column.javaClass, "getTracking", paramCount = 0)
                                .also { trackingMethod = it }
                        method.invoke(column) as? Boolean ?: false
                    }.getOrDefault(false)
                    if (!tracking) return@runCatching
                    val level = progressToLevel(seekBar.max, progress)
                    if (lastSliderLevels[instance] == level) return@runCatching
                    lastSliderLevels[instance] = level
                    val now = SystemClock.uptimeMillis()
                    if (now - lastSliderHapticAt < MIN_STEP_HAPTIC_INTERVAL_MS) return@runCatching
                    lastSliderHapticAt = now
                    fireSliderStepHaptic(instance, seekBar)
                }
                result
            }
        }.onFailure { Log.w(TAG, "[VolumeHaptic] hook onProgressChanged failed", it) }

        Log.w(TAG, "[VolumeAnim] native hooks installed, animOn=$animOn, effect=$effectMode, stepHaptic=$stepHapticOn")
    }

    /**
     * 首次拿到 VolumePanelViewController 实例时，用其视图 Context 注册配置同步接收器。
     * 避免依赖 ActivityThread#currentApplication 这类 boot classpath 隐藏 API。
     */
    private fun ensureLiveSync(controller: Any?) {
        if (liveSyncRegistered) return
        val ctx = runCatching {
            (Reflect.getObjectField(controller, "mVolumeView") as? View)?.context
                ?: (Reflect.getObjectField(controller, "mContext") as? Context)
        }.getOrNull()
        if (ctx == null) {
            if (!liveSyncCtxWarned) {
                liveSyncCtxWarned = true
                Log.w(TAG, "[VolumeAnim] live sync context not ready, will retry")
            }
            return
        }
        liveSyncRegistered = true
        // 注册前补读一次远程配置，覆盖「开机后到首次调音量之间改过设置」的情况
        loadPrefs()
        registerLiveSync(ctx.applicationContext ?: ctx)
        Log.w(TAG, "[VolumeAnim] live sync registered, animOn=$animOn, effect=$effectMode, stepHaptic=$stepHapticOn")
    }

    /** App 写入配置后广播全量键值，注入进程实时更新内存态（零延迟同步） */
    @SuppressLint("UnspecifiedRegisterReceiverFlag") // API 33 以下分支无 flag 要求
    private fun registerLiveSync(appContext: Context) {
        runCatching {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (intent?.getStringExtra(PrefsLiveSync.EXTRA_PREFS_NAME) != PREFS_NAME) return
                    @Suppress("UNCHECKED_CAST")
                    val map = intent.getSerializableExtra(PrefsLiveSync.EXTRA_PREFS_MAP) as? Map<String, String> ?: return
                    animOn = PrefsLiveSync.decodeBoolean(map[KEY_ENABLE], animOn)
                    effectMode = PrefsLiveSync.decodeInt(map[KEY_EFFECT], effectMode)
                    stepHapticOn = PrefsLiveSync.decodeBoolean(map[KEY_STEP_HAPTIC], stepHapticOn)
                    Log.w(TAG, "[VolumeAnim] live sync, animOn=$animOn, effect=$effectMode, stepHaptic=$stepHapticOn")
                }
            }
            val filter = IntentFilter(PrefsLiveSync.ACTION_PREFS_CHANGED)
            val scheduler = Handler(Looper.getMainLooper())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.registerReceiver(
                    receiver, filter, PrefsLiveSync.PREFS_SYNC_PERMISSION, scheduler, Context.RECEIVER_EXPORTED
                )
            } else {
                appContext.registerReceiver(receiver, filter, PrefsLiveSync.PREFS_SYNC_PERMISSION, scheduler)
            }
        }.onFailure { Log.w(TAG, "[VolumeAnim] register live sync failed", it) }
    }

    private fun loadPrefs() {
        runCatching {
            animOn = XposedRuntime.prefBoolean(PREFS_NAME, KEY_ENABLE, false)
            effectMode = XposedRuntime.prefString(PREFS_NAME, KEY_EFFECT, "0").toIntOrNull()
                ?: SHIFT_ONLY
            stepHapticOn = XposedRuntime.prefBoolean(PREFS_NAME, KEY_STEP_HAPTIC, false)
        }.onFailure { Log.w(TAG, "[VolumeAnim] load prefs failed", it) }
    }

    private fun handleLevelChanged(instance: Any?, state: Any?) {
        if (!animOn) return
        if (instance == null) return
        val level = stateLevel(state)
        if (level < 0) return
        // 基准始终更新（面板未显示时的按键也计入），保证下一次可见按键能正确判向
        val prev = lastLevels.put(instance, level) ?: return
        if (level == prev) return
        val view = Reflect.getObjectField(instance, "mVolumeView") as? View ?: return
        // 仅对实际显示中的面板做动效：SystemUI 内存在两个 VolumePanelViewController 实例
        // （needShowDialog 不同），未显示实例的回调会与可见实例重复/反向触发。
        if (!view.isShown) return
        animate(view, level > prev)
    }

    /**
     * 从回调 State 读取活跃流的权威级别。
     * 不能读 slider.progress：它是动画中间值，同一回调内前后读取无差异，且滞后于真实级别。
     */
    private fun stateLevel(state: Any?): Int = runCatching {
        val activeStream = Reflect.getIntField(state, "activeStream")
        val states = Reflect.getObjectField(state, "states")
        val streamState = Reflect.callMethod(states, "get", activeStream) ?: return -1
        Reflect.getIntField(streamState, "level")
    }.getOrDefault(-1)

    private fun animate(view: View, top: Boolean) {
        shift = if (effectMode == STRETCH) 50f else 25f

        val anim = animator ?: ValueAnimator().also { animator = it }
        if (anim.isRunning) anim.cancel()
        anim.removeAllUpdateListeners()
        anim.addUpdateListener {
            val value = it.animatedValue as Float
            when (effectMode) {
                STRETCH -> {
                    view.scaleX = 1f - value.absoluteValue / (shift * 8)
                    view.scaleY = 1f + value.absoluteValue / (shift * 20)
                }
                SCALE -> {
                    view.scaleX = 1f - value / (shift * 15)
                    view.scaleY = 1f - value / (shift * 15)
                }
                // 位移模式：显式复位缩放，避免从拉伸/缩放模式切换后残留中间缩放值
                else -> {
                    view.scaleX = 1f
                    view.scaleY = 1f
                }
            }
            view.translationY = value
        }
        anim.duration = 800
        anim.interpolator = PathInterpolator(0.39f, 1.48f, 0.44f, 1.07f)
        anim.setFloatValues(view.translationY, if (top) -shift else shift, 0f)
        anim.start()
    }

    /** 音量键一档一档调整时的步进震动 */
    private fun fireKeyStepHaptic(controller: Any?) {
        runCatching {
            if (controller == null) return
            val view = Reflect.getObjectField(controller, "mVolumeView") as? View ?: return
            val handler = Reflect.getObjectField(controller, "mWorkerHandler")
            performStepHaptic(handler, view)
        }.onFailure { Log.w(TAG, "[VolumeHaptic] key step haptic failed", it) }
    }

    /** 音量条滑块拖动到新的一档时的步进震动 */
    private fun fireSliderStepHaptic(listener: Any, view: View) {
        runCatching {
            // 内部类通过 this$0 持有外层面板实例，取其 mWorkerHandler；取不到时传 null（同线程内联执行）
            val outer = runCatching { Reflect.getObjectField(listener, "this\$0") }.getOrNull()
            val handler = outer?.let { c ->
                runCatching { Reflect.getObjectField(c, "mWorkerHandler") }.getOrNull()
            }
            performStepHaptic(handler, view)
        }.onFailure { Log.w(TAG, "[VolumeHaptic] slider step haptic failed", it) }
    }

    /** 复用官方震动入口，触感与长按音量键一致 */
    private fun performStepHaptic(handler: Any?, view: View) {
        val method = volumeHapticMethod ?: return
        method.invoke(null, handler, view, EFFECT_STEP_HAPTIC)
    }

    /** 与官方 miui.systemui.util.VolumeUtils.progressToLevel 一致：progress(0..max) → 音量级别 */
    private fun progressToLevel(max: Int, progress: Int): Int {
        if (max <= 0 || progress <= 0) return 0
        val levels = max / 1000
        if (levels <= 1) return 0
        return (progress.toLong() * (levels - 1) / max).toInt() + 1
    }
}
