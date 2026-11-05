package moe.chenxy.miuiextra.hooker.entity.systemui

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
import moe.chenxy.miuiextra.utils.PrefsLiveSync
import java.util.WeakHashMap
import kotlin.math.absoluteValue

/**
 * 音量面板动效 Hook —— HyperOS4 原生 SystemUI 架构适配版。
 *
 * Hook 点为 VolumePanelViewController 的原生音量按键动效方法（取代旧版震动反馈旁路）：
 * - performKeyAnimFromVolumeChange(isShowUI, isVolumeUp, isVolumeDown)：每次音量键按下都会回调
 *   （含音量已满/已空时继续按键），据此驱动动效，因此满/空边界同样有动效。
 *
 * 配置读取策略（保证「重启手机 / 重启 SystemUI / 运行中修改」三类场景一致生效）：
 * 1. Hook 安装时读取一次配置作为初值；
 * 2. 每次触发时按 500ms 节流重读配置——保证运行中切换开关/动效也能即时生效；
 * 3. 同时接收 App 写入配置后广播的全量键值，做到零延迟同步。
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

    /** 无效音量级别（读不到活跃列时返回） */
    private const val NO_LEVEL = Int.MIN_VALUE

    /** 配置重读节流间隔：保证运行中修改能秒级生效，同时避免频繁文件 IO */
    private const val RECHECK_INTERVAL_MS = 500L

    @Volatile
    private var animOn = false

    @Volatile
    private var effectMode = SHIFT_ONLY

    @Volatile
    private var stepHapticOn = false

    private var lastCheckUptime = 0L

    /** 每个 VolumePanelViewController 实例（普通面板 / 控制中心面板）各自的音量基准 */
    private val lastLevels = WeakHashMap<Any, Int>()

    /** 滑块拖动时每个 VolumeSeekBarChangeListener 上次触发的音量级别（判定「一级」变化用） */
    private val lastSliderLevels = WeakHashMap<Any, Int>()

    /** 滑块拖动上次步进震动的时刻（节流用） */
    private var lastSliderHapticAt = 0L

    private var animator: ValueAnimator? = null
    private var shift = 25f

    fun onHook() {
        loadPrefs()
        registerLiveSync()

        // 原生音量按键动效方法：每次音量键按下（含满/空边界）都会回调，是驱动动效的唯一入口。
        // 不额外 Hook onStateChangedH —— 它只在级别真正变化时回调，满/空时不会触发导致无动效。
        val controller = Reflect.loadClass(
            "com.android.systemui.miui.volume.VolumePanelViewController", classLoader
        )
        runCatching {
            val method = Reflect.findMethod(controller, "performKeyAnimFromVolumeChange", paramCount = 3)
            method.intercept { chain ->
                val result = chain.proceed()
                val isVolumeUp = chain.args.getOrNull(1) as? Boolean ?: false
                runCatching { handle(chain.thisObject, isVolumeUp) }
                result
            }
        }.onFailure { Log.w(TAG, "[VolumeAnim] hook performKeyAnimFromVolumeChange failed", it) }

        // 步进音量震动反馈：官方仅在「长按 / 到达边界」时震动，开关开启后为一档一档调整补上震动。
        // 音量键路径：performHapticFeedBack(isLongPress, isMax, isMin) 仅在「非长按且非边界」时官方不震。
        runCatching {
            val method = Reflect.findMethod(controller, "performHapticFeedBack", paramCount = 3)
            method.intercept { chain ->
                val result = chain.proceed()
                runCatching {
                    ensurePrefs()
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
                    ensurePrefs()
                    if (!stepHapticOn) return@runCatching
                    val seekBar = chain.args.getOrNull(0) as? SeekBar ?: return@runCatching
                    val progress = chain.args.getOrNull(1) as? Int ?: return@runCatching
                    val fromUser = chain.args.getOrNull(2) as? Boolean ?: false
                    // 仅用户拖动时触发，过滤面板回写 progress 造成的回调
                    if (!fromUser) return@runCatching
                    // 边界由官方震动，跳过
                    if (progress <= seekBar.min || progress >= seekBar.max) return@runCatching
                    val instance = chain.thisObject ?: return@runCatching
                    val column = Reflect.getObjectField(instance, "mColumn")
                    val tracking = Reflect.callMethod(column, "getTracking") as? Boolean ?: false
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

    /** App 写入配置后广播全量键值，注入进程实时更新内存态（零延迟同步） */
    private fun registerLiveSync() {
        runCatching {
            val app = Reflect.callStaticMethod(
                Reflect.loadClass("android.app.ActivityThread"), "currentApplication"
            ) as? Context ?: return

            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (intent?.getStringExtra(PrefsLiveSync.EXTRA_PREFS_NAME) != PREFS_NAME) return
                    @Suppress("UNCHECKED_CAST")
                    val map = intent.getSerializableExtra(PrefsLiveSync.EXTRA_PREFS_MAP) as? Map<String, String> ?: return
                    animOn = PrefsLiveSync.decodeBoolean(map[KEY_ENABLE], animOn)
                    effectMode = PrefsLiveSync.decodeInt(map[KEY_EFFECT], effectMode)
                    stepHapticOn = PrefsLiveSync.decodeBoolean(map[KEY_STEP_HAPTIC], stepHapticOn)
                    lastCheckUptime = SystemClock.uptimeMillis()
                    Log.w(TAG, "[VolumeAnim] live sync, animOn=$animOn, effect=$effectMode, stepHaptic=$stepHapticOn")
                }
            }
            val filter = IntentFilter(PrefsLiveSync.ACTION_PREFS_CHANGED)
            val scheduler = Handler(Looper.getMainLooper())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                app.registerReceiver(
                    receiver, filter, PrefsLiveSync.PREFS_SYNC_PERMISSION, scheduler, Context.RECEIVER_EXPORTED
                )
            } else {
                app.registerReceiver(receiver, filter, PrefsLiveSync.PREFS_SYNC_PERMISSION, scheduler)
            }
        }.onFailure { Log.w(TAG, "[VolumeAnim] register live sync failed", it) }
    }

    /**
     * 触发时按节流刷新配置（音量动效与步进震动开关共用）。
     *
     * 无论当前开关状态如何都按节流重读，保证「运行中改开关 / 改动效」都能即时生效。
     */
    private fun ensurePrefs() {
        val now = SystemClock.uptimeMillis()
        if (now - lastCheckUptime >= RECHECK_INTERVAL_MS) {
            lastCheckUptime = now
            loadPrefs()
        }
    }

    private fun loadPrefs() {
        runCatching {
            val prefs = XposedRuntime.remotePreferences(PREFS_NAME)
            animOn = prefs?.getBoolean(KEY_ENABLE, false) ?: false
            effectMode = prefs?.getString(KEY_EFFECT, "0")?.toIntOrNull() ?: SHIFT_ONLY
            stepHapticOn = prefs?.getBoolean(KEY_STEP_HAPTIC, false) ?: false
        }.onFailure { Log.w(TAG, "[VolumeAnim] load prefs failed", it) }
    }

    private fun handle(instance: Any?, isVolumeUp: Boolean) {
        ensurePrefs()
        if (!animOn) return
        if (instance == null) return
        val view = Reflect.getObjectField(instance, "mVolumeView") as? View ?: return
        // 仅对实际显示中的面板做动效：SystemUI 内存在两个 VolumePanelViewController 实例
        // （needShowDialog 不同），未显示实例的回调会与可见实例重复/反向触发。
        if (!view.isShown) return

        val level = activeLevel(instance)
        val prev = lastLevels[instance]

        // 方向：优先用音量级别增减；级别未变（已满/已空边界）或首次触发时用按键方向兜底
        val top = when {
            prev == null || level == NO_LEVEL -> isVolumeUp
            level > prev -> true
            level < prev -> false
            else -> isVolumeUp
        }
        if (level != NO_LEVEL) lastLevels[instance] = level

        animate(view, top)
    }

    /** 读取活跃音量列的进度作为音量级别（增减方向判定用） */
    private fun activeLevel(instance: Any): Int = runCatching {
        val column = Reflect.callMethod(instance, "getActiveColumn")
        (Reflect.getObjectField(column, "slider") as SeekBar).progress
    }.getOrDefault(NO_LEVEL)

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
            performStepHaptic(handler, view, "key")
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
            performStepHaptic(handler, view, "slider")
        }.onFailure { Log.w(TAG, "[VolumeHaptic] slider step haptic failed", it) }
    }

    /** 复用官方震动入口，触感与长按音量键一致 */
    private fun performStepHaptic(handler: Any?, view: View, source: String) {
        val util = Reflect.loadClass("com.android.systemui.miui.volume.VolumeUtil", classLoader)
        Reflect.callStaticMethod(util, "performHapticFeedback", handler, view, EFFECT_STEP_HAPTIC)
    }

    /** 与官方 miui.systemui.util.VolumeUtils.progressToLevel 一致：progress(0..max) → 音量级别 */
    private fun progressToLevel(max: Int, progress: Int): Int {
        if (max <= 0 || progress <= 0) return 0
        val levels = max / 1000
        if (levels <= 1) return 0
        return (progress.toLong() * (levels - 1) / max).toInt() + 1
    }
}
