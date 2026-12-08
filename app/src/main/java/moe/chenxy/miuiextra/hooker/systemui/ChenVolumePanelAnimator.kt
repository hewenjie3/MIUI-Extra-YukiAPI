package moe.chenxy.miuiextra.hooker.systemui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.KeyEvent
import android.view.animation.DecelerateInterpolator
import android.view.animation.Interpolator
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
 * 方向与「松手」来源：
 * - 按键：system_server 的 PhoneWindowManager 把音量键 DOWN/UP 经 relay 转发到本进程，
 *   DOWN → hold(KEYCODE_VOLUME_UP ? 向上 : 向下)，UP → release()；
 * - 触摸：滑块原始 MotionEvent 的 Y 位移判向并保持，ACTION_UP/CANCEL 结束回弹。
 *
 * 连续调节期间只保持偏移、不逐档回弹；只有松手/拖动结束才回弹一次。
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

    /** 连续调节时移到偏移位置的时长；回弹只在松手后播放一次 */
    private const val HOLD_DURATION_MS = 150L
    private const val RELEASE_DURATION_MS = 800L

    /** 触摸方向死区（dp）：过滤手指微抖与 State 回写带来的 Y 抖动 */
    private const val TOUCH_DEAD_ZONE_DP = 8f

    /** 音量面板视图类名：从被触摸的滑块向上找到它作为动效目标 */
    private const val PANEL_VIEW_CLASS = "com.android.systemui.miui.volume.MiuiVolumeDialogView"

    /** 快速点按后等待面板显示的窗口：AudioService 状态回调通常晚于按键抬起 */
    private const val KEY_ARM_WINDOW_MS = 600L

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

    /** 滑块拖动时每个 VolumeSeekBarChangeListener 上次触发的音量级别（判定「一级」变化用） */
    private val lastSliderLevels = WeakHashMap<Any, Int>()

    /** 滑块拖动上次步进震动的时刻（节流用） */
    private var lastSliderHapticAt = 0L

    private var animator: ValueAnimator? = null

    /** 回弹曲线保留原有轻微过冲，仅在松手时播放一次 */
    private val bounceInterpolator = PathInterpolator(0.39f, 1.48f, 0.44f, 1.07f)

    /** 当前正在做动效的可见面板视图（SystemUI 内有两个控制器实例，只动可见那个） */
    private var activeView: View? = null

    /** 连续调节期间保持的偏移目标（±shift），0 表示已回弹 */
    private var heldTarget = 0f

    /** 当前动画中间值，方向切换时从这里继续，避免跳变 */
    private var currentValue = 0f

    /** 当前拖动滑块对应的面板视图；null 表示未在拖动 */
    private var touchPanelView: View? = null

    /** 拖动方向基准 Y 与死区（px） */
    private var touchAnchorY = 0f
    private var touchDeadZonePx = 24f

    /** 最近一次按键方向；面板尚未显示时暂存，等首次状态回调确认已显示后再保持 */
    private var pendingKeyTop: Boolean? = null

    /** 快速点按在抬起时面板仍不可见的方向；等这次按键触发的首个可见状态回调播放脉冲 */
    private var armedKeyTop: Boolean? = null
    private var armedKeyAt = 0L

    /** 最近一次确认可见的面板视图，供后续按键复用 */
    private var lastShownView: View? = null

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

        // 方向与松手来自 system_server 的按键 relay；onStateChangedH 只负责初始化配置同步，
        // 以及在面板显示后补上向下暂存的按键方向。
        val controller = Reflect.loadClassOrNull(
            "com.android.systemui.miui.volume.VolumePanelViewController", classLoader
        )
        if (controller == null) {
            Log.w(TAG, "[VolumeAnim] VolumePanelViewController not found, skip")
            return
        }
        // 状态回调只用于两件事：初始化配置同步、以及确认面板已显示后补上暂存的按键方向
        runCatching {
            val method = Reflect.findMethod(controller, "onStateChangedH", paramCount = 1)
            method.intercept { chain ->
                val result = chain.proceed()
                runCatching { ensureLiveSync(chain.thisObject) }
                runCatching { flushPendingKey(chain.thisObject) }
                result
            }
        }.onFailure { Log.w(TAG, "[VolumeAnim] hook onStateChangedH failed", it) }

        // 仅在边界按键时抑制官方 SliderKeyAnim（方向与松手均由 relay 的音量键事件驱动）
        runCatching {
            val method = Reflect.findMethod(controller, "performKeyAnimFromVolumeChange", paramCount = 3)
            method.intercept { chain ->
                runCatching { ensureLiveSync(chain.thisObject) }
                val showUI = chain.args.getOrNull(0) as? Boolean ?: false
                val isMax = chain.args.getOrNull(1) as? Boolean ?: false
                val isMin = chain.args.getOrNull(2) as? Boolean ?: false
                if (!animOn || !showUI || (!isMax && !isMin)) return@intercept chain.proceed()
                val view = Reflect.getObjectField(chain.thisObject, "mVolumeView") as? View
                    ?: return@intercept chain.proceed()
                if (!view.isShown) return@intercept chain.proceed()
                null
            }
        }.onFailure { Log.w(TAG, "[VolumeAnim] hook performKeyAnimFromVolumeChange failed", it) }

        // 面板显示时记录可见视图；有待处理方向则尝试消费（pending 可见即 hold；快速点按等 attach 后补脉冲）
        runCatching {
            val method = Reflect.findMethod(controller, "showVolumePanelH", paramCount = 1)
            method.intercept { chain ->
                val result = chain.proceed()
                runCatching {
                    val view = Reflect.getObjectField(chain.thisObject, "mVolumeView") as? View
                    if (view != null) {
                        lastShownView = view
                        if (pendingKeyTop != null && view.isShown) {
                            flushPendingKey(chain.thisObject)
                        } else if (armedKeyTop != null) {
                            armPulseWhenShown(view)
                        }
                    }
                }
                result
            }
        }.onFailure { Log.w(TAG, "[VolumeAnim] hook showVolumePanelH failed", it) }

        // 面板真正隐藏时清除残留变换，避免非按键来源的档位变化把视图长期留在偏移位置
        runCatching {
            val method = Reflect.findMethod(controller, "dismissVolumePanel", paramCount = 1)
            method.intercept { chain ->
                val result = chain.proceed()
                runCatching { resetActive() }
                result
            }
        }.onFailure { Log.w(TAG, "[VolumeAnim] hook dismissVolumePanel failed", it) }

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
                    val bar = chain.args.getOrNull(0) as? SeekBar ?: return@runCatching
                    val value = chain.args.getOrNull(1) as? Int ?: return@runCatching
                    val fromUser = chain.args.getOrNull(2) as? Boolean ?: false
                    // 仅用户拖动时触发，过滤面板回写 progress 造成的回调
                    if (!fromUser) return@runCatching
                    // 边界由官方震动，跳过
                    if (value <= bar.min || value >= bar.max) return@runCatching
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
                    val level = progressToLevel(bar.max, value)
                    if (lastSliderLevels[instance] == level) return@runCatching
                    lastSliderLevels[instance] = level
                    val now = SystemClock.uptimeMillis()
                    if (now - lastSliderHapticAt < MIN_STEP_HAPTIC_INTERVAL_MS) return@runCatching
                    lastSliderHapticAt = now
                    fireSliderStepHaptic(instance, bar)
                }
                result
            }
            // 触摸链路：直接用滑块原始 MotionEvent 判向与松手（官方 drag 动画同样使用原始 getY）
            val seekBarClass = Reflect.loadClass(
                "com.android.systemui.miui.volume.MiuiVolumeSeekBar", classLoader
            )
            Reflect.findMethod(seekBarClass, "dispatchTouchEvent", paramCount = 1).intercept { chain ->
                val result = chain.proceed()
                runCatching {
                    handleSliderTouch(chain.thisObject as? View, chain.args.getOrNull(0) as? MotionEvent)
                }
                result
            }
        }.onFailure { Log.w(TAG, "[VolumeAnim] hook slider failed", it) }

        // 音量键 DOWN/UP 由 system_server（PhoneWindowManager）经 relay 转发，作为方向与松手来源
        ChenInputEventDispatcher.setVolumeKeyListener(object : VolumeKeyListener {
            override fun onVolumeKey(keyCode: Int, action: Int) = handleVolumeKey(keyCode, action)
        })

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
        // 注册前补读一次远程配置，覆盖「开机后到首次调音量之间改过设置」的情况
        loadPrefs()
        // 注册失败时不置位，下次回调会重试；避免一次失败导致运行时改配置永久不生效
        if (!registerLiveSync(ctx.applicationContext ?: ctx)) return
        liveSyncRegistered = true
        Log.w(TAG, "[VolumeAnim] live sync registered, animOn=$animOn, effect=$effectMode, stepHaptic=$stepHapticOn")
    }

    /** App 写入配置后广播全量键值，注入进程实时更新内存态（零延迟同步）；返回是否注册成功 */
    private fun registerLiveSync(appContext: Context): Boolean =
        PrefsLiveSync.registerReceiver(appContext, PREFS_NAME) { map ->
            val wasOn = animOn
            animOn = PrefsLiveSync.decodeBoolean(map[KEY_ENABLE], animOn)
            effectMode = PrefsLiveSync.decodeInt(map[KEY_EFFECT], effectMode)
            stepHapticOn = PrefsLiveSync.decodeBoolean(map[KEY_STEP_HAPTIC], stepHapticOn)
            // 运行中关闭开关时立即复位，避免视图停留在偏移状态
            if (wasOn && !animOn) runCatching { resetActive() }
            Log.w(TAG, "[VolumeAnim] live sync, animOn=$animOn, effect=$effectMode, stepHaptic=$stepHapticOn")
        }

    private fun loadPrefs() {
        runCatching {
            animOn = XposedRuntime.prefBoolean(PREFS_NAME, KEY_ENABLE, false)
            effectMode = XposedRuntime.prefString(PREFS_NAME, KEY_EFFECT, "0").toIntOrNull()
                ?: SHIFT_ONLY
            stepHapticOn = XposedRuntime.prefBoolean(PREFS_NAME, KEY_STEP_HAPTIC, false)
        }.onFailure { Log.w(TAG, "[VolumeAnim] load prefs failed", it) }
    }

    /**
     * 面板首次可见后补上暂存的按键方向：音量键 DOWN 可能早于面板显示，
     * 此时只记录方向，等状态回调确认视图已显示再保持。
     */
    private fun flushPendingKey(instance: Any?) {
        // 无待处理方向时直接返回，避免每次状态回调都重复反射查找 mVolumeView
        if (pendingKeyTop == null && armedKeyTop == null) return
        if (!animOn || touchPanelView != null) {
            pendingKeyTop = null
            armedKeyTop = null
            return
        }
        val view = Reflect.getObjectField(instance, "mVolumeView") as? View ?: return
        if (!view.isShown) return
        val pending = pendingKeyTop
        if (pending != null) {
            pendingKeyTop = null
            lastShownView = view
            hold(view, pending)
            return
        }
        val armed = armedKeyTop ?: return
        if (SystemClock.uptimeMillis() - armedKeyAt > KEY_ARM_WINDOW_MS) {
            armedKeyTop = null
            return
        }
        // 快速点按：抬起时面板尚未显示，这里播放一次完整脉冲
        armedKeyTop = null
        playPulse(view, armed)
    }

    /** 面板显示后等待视图真正 attach，再消费快速点按方向并播放一次脉冲 */
    private fun armPulseWhenShown(view: View) {
        val top = armedKeyTop ?: return
        if (view.isShown) {
            armedKeyTop = null
            playPulse(view, top)
            return
        }
        if (SystemClock.uptimeMillis() - armedKeyAt > KEY_ARM_WINDOW_MS) {
            armedKeyTop = null
            return
        }
        view.postDelayed({ armPulseWhenShown(view) }, 32L)
    }

    /** system_server 转发的音量键：DOWN 开始保持，UP 结束回弹 */
    private fun handleVolumeKey(keyCode: Int, action: Int) {
        if (!animOn || touchPanelView != null) return
        if (action == KeyEvent.ACTION_UP) {
            val pending = pendingKeyTop
            pendingKeyTop = null
            if (pending != null) {
                val view = lastShownView
                if (view != null && view.isShown) {
                    playPulse(view, pending)
                } else {
                    // 抬起时面板还没显示：等这次按键触发的首个可见状态回调再播脉冲
                    armedKeyTop = pending
                    armedKeyAt = SystemClock.uptimeMillis()
                }
            } else {
                release()
            }
            return
        }
        if (action != KeyEvent.ACTION_DOWN) return
        val top = keyCode == KeyEvent.KEYCODE_VOLUME_UP
        armedKeyTop = null
        val view = lastShownView
        if (view != null && view.isShown) {
            pendingKeyTop = null
            hold(view, top)
        } else {
            pendingKeyTop = top
        }
    }

    /**
     * 连续调节期间保持偏移：只朝最新方向移动，目标未变时不重启动画，
     * 从而避免长按 / 拖动逐档触发导致的抽搐。
     */
    private fun hold(view: View, top: Boolean) {
        if (activeView !== view) {
            activeView?.let { resetView(it) }
            activeView = view
            currentValue = 0f
            heldTarget = 0f
        }
        val target = if (top) -shift() else shift()
        if (target == heldTarget) return
        heldTarget = target
        animateValues(view, floatArrayOf(currentValue, target), HOLD_DURATION_MS, DecelerateInterpolator())
    }

    /**
     * 松手 / 拖动结束：位移已到位则直接回弹；
     * 快速点按在位移未完成时就松手，补成一次完整「出去→回来」脉冲，保证动效可见。
     */
    private fun release() {
        val view = activeView ?: return
        val target = heldTarget
        heldTarget = 0f
        val values = if ((currentValue - target).absoluteValue < 0.5f) {
            floatArrayOf(target, 0f)
        } else {
            floatArrayOf(currentValue, target, 0f)
        }
        animateValues(view, values, RELEASE_DURATION_MS, bounceInterpolator) {
            activeView = null
            currentValue = 0f
            resetView(view)
        }
    }

    /** 播放一次完整脉冲（首次唤起 / 快速点按：位移未完成就松手） */
    private fun playPulse(view: View, top: Boolean) {
        lastShownView = view
        hold(view, top)
        release()
    }

    private fun animateValues(
        view: View,
        values: FloatArray,
        duration: Long,
        interpolator: Interpolator,
        onEnd: (() -> Unit)? = null,
    ) {
        val anim = animator ?: ValueAnimator().also { animator = it }
        // 先摘除监听再 cancel，避免旧动画的 onAnimationEnd 把新状态复位
        anim.removeAllUpdateListeners()
        anim.removeAllListeners()
        anim.cancel()
        anim.addUpdateListener {
            val value = it.animatedValue as Float
            currentValue = value
            applyValue(view, value)
        }
        if (onEnd != null) {
            anim.addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) = onEnd()
            })
        }
        anim.duration = duration
        anim.interpolator = interpolator
        anim.setFloatValues(*values)
        anim.start()
    }

    private fun applyValue(view: View, value: Float) {
        val base = shift()
        when (effectMode) {
            STRETCH -> {
                view.scaleX = 1f - value.absoluteValue / (base * 8)
                view.scaleY = 1f + value.absoluteValue / (base * 20)
            }
            SCALE -> {
                view.scaleX = 1f - value / (base * 15)
                view.scaleY = 1f - value / (base * 15)
            }
            // 位移模式：显式复位缩放，避免从拉伸/缩放模式切换后残留中间缩放值
            else -> {
                view.scaleX = 1f
                view.scaleY = 1f
            }
        }
        view.translationY = value
    }

    private fun shift(): Float = if (effectMode == STRETCH) 50f else 25f

    /** 滑块触摸：原始 Y 位移判向（带死区），UP/CANCEL 松手回弹 */
    private fun handleSliderTouch(bar: View?, event: MotionEvent?) {
        if (bar == null || event == null || !animOn) return
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pendingKeyTop = null
                armedKeyTop = null
                touchDeadZonePx = TOUCH_DEAD_ZONE_DP * bar.resources.displayMetrics.density
                // rawY 为屏幕坐标，不受滑块/面板自身动画变换影响，避免拖动中方向被判反
                touchAnchorY = event.rawY
                touchPanelView = findPanelView(bar)?.also { lastShownView = it }
            }
            MotionEvent.ACTION_MOVE -> {
                val panel = touchPanelView ?: return
                val dy = event.rawY - touchAnchorY
                if (dy.absoluteValue < touchDeadZonePx) return
                hold(panel, dy < 0f)
                touchAnchorY = event.rawY
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                touchPanelView = null
                release()
            }
        }
    }

    /** 从被触摸的滑块向上找到音量面板视图 */
    private fun findPanelView(bar: View): View? {
        var current: View? = bar
        while (current != null) {
            if (current.javaClass.name == PANEL_VIEW_CLASS) return current
            current = current.parent as? View
        }
        return null
    }

    private fun resetView(view: View) {
        view.scaleX = 1f
        view.scaleY = 1f
        view.translationY = 0f
    }

    /** 中断动效并复位当前视图（关闭开关 / 面板隐藏时调用） */
    private fun resetActive() {
        animator?.cancel()
        activeView?.let { resetView(it) }
        activeView = null
        currentValue = 0f
        heldTarget = 0f
        pendingKeyTop = null
        armedKeyTop = null
        touchPanelView = null
        touchAnchorY = 0f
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
