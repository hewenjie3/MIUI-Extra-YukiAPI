package moe.chenxy.miuiextra.hooker.framework

import android.os.SystemClock
import android.os.VibrationEffect
import moe.chenxy.miuiextra.util.ChenUtils
import moe.chenxy.miuiextra.xposed.Reflect
import moe.chenxy.miuiextra.xposed.XposedRuntime
import moe.chenxy.miuiextra.xposed.intercept
import java.lang.reflect.Constructor
import java.util.concurrent.ConcurrentHashMap

/**
 * system_server 侧震动映射 Hooker：按设置页配置把 App 请求的预置效果 ID 重映射为
 * 目标 ID，并可改写震动强度；映射表整体替换热更新，未命中时保持系统原行为。
 *
 * @author Art_Chen
 * @since 2024-06-22
 */
object VibratorMapHooker {
    private val vibratorPrefs
        get() = XposedRuntime.remotePreferences("chen_vibrator_settings")
    private val vibratorEffectPrefs
        get() = XposedRuntime.remotePreferences("chen_vibrator_effect_settings")

    @Volatile
    private var mLastPerformEffect: Long = 0

    /** 映射快照：整体替换发布，避免并发读到 clear 后的半成品映射 */
    @Volatile
    private var mEffectMap: Map<Int, Int> = emptyMap()

    /**
     * NativeWrapper#perform 是否支持 stepId 参数（HyperOS4 新增）
     * 为 null 表示尚未探测，避免在振动热路径上重复反射
     */
    private var mSupportPerformStepId: Boolean? = null

    /** android.os.vibrator.PrebakedSegment（隐藏类），HyperOS4 用它触发预置振动效果 */
    private val prebakedSegmentClass by lazy {
        Reflect.loadClass("android.os.vibrator.PrebakedSegment")
    }

    /** android.os.VibrationEffect$Composed（隐藏类），HyperOS4 预置振动 step 内持有 */
    private val composedClass by lazy {
        Reflect.loadClass("android.os.VibrationEffect\$Composed")
    }

    /** PrebakedSegment(effectId, shouldFallback, effectStrength) 构造器，振动热路径缓存 */
    private val prebakedSegmentConstructor: Constructor<*> by lazy {
        prebakedSegmentClass.getDeclaredConstructor(
            Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
            Int::class.javaPrimitiveType
        ).apply { isAccessible = true }
    }

    /** 各类 vibrator 实例是否支持 on(long, long, PrebakedSegment)（HyperOS4），按运行时类型缓存 */
    private val prebakedOnSupportCache = ConcurrentHashMap<Class<*>, Boolean>()

    private val longType = java.lang.Long.TYPE
    private val floatType = java.lang.Float.TYPE

    @Volatile
    var needRemap = false

    fun onHook() {
        // HyperOS4(Android17) 调整了振动相关方法签名，先探测系统实际签名再注册 Hook
        val vibratorController = Reflect.loadClass("com.android.server.vibrator.VibratorController")
        // 新签名：on(long vibrationId, long stepId, long milliseconds)
        val isNewVibratorOn = ChenUtils.hasMethodSignature(
            vibratorController, "on", longType, longType, longType
        )
        // 新签名：on(long vibrationId, long stepId, PrebakedSegment)
        val isNewPrebakedOn = ChenUtils.hasMethodSignature(
            vibratorController, "on", longType, longType, prebakedSegmentClass
        )

        // Hook for Normal Vibrator Remap
        // 旧签名：on(long milliseconds, long vibrationId)
        val onMillis = Reflect.findMethod(
            vibratorController, "on",
            parameterTypes = if (isNewVibratorOn) {
                arrayOf(longType, longType, longType)
            } else {
                arrayOf(longType, longType)
            }
        )
        onMillis.intercept { chain ->
            // 新签名中 milliseconds 为第 3 个参数，第 1、2 个参数分别为 vibrationId、stepId
            val args = chain.args
            val millis = if (isNewVibratorOn) args[2] as Long else args[0] as Long
            val vibrationId = if (isNewVibratorOn) args[0] as Long else args[1] as Long
            val stepId = if (isNewVibratorOn) args[1] as Long else 0L
            needRemap =
                getBoolean(vibratorPrefs, "enable_vibrator_remap", false) && millis < 500

            if (needRemap) {
                val id = mapMillisRangeToID(millis)
                if (id != -1L) {
                    val instance = chain.thisObject ?: return@intercept chain.proceed()
                    vibratorPerformEffect(instance, id, getRemapStrength(), vibrationId, stepId)
                    return@intercept 0L
                }
            }
            chain.proceed()
        }

        // Remap Prebaked Vibrate
        // 旧签名：on(PrebakedSegment, long)
        val onPrebaked = Reflect.findMethod(
            vibratorController, "on",
            parameterTypes = if (isNewPrebakedOn) {
                arrayOf(longType, longType, prebakedSegmentClass)
            } else {
                arrayOf(prebakedSegmentClass, longType)
            }
        )
        onPrebaked.intercept { chain ->
            val args = chain.args
            if (getBoolean(vibratorEffectPrefs, "enable_vibrator_effect_remap", false)) {
                initEffectMap()
                // 新签名中 PrebakedSegment 为第 3 个参数
                val segment = if (isNewPrebakedOn) args[2] else args[0]
                val effectId = Reflect.callMethod(segment, "getEffectId") as Int

                if (mEffectMap.containsKey(effectId)) {
                    // PrebakedSegment 为可变对象，直接改写其 mEffectId 字段即可
                    Reflect.setObjectField(segment, "mEffectId", mEffectMap[effectId])
                }
            }
            chain.proceed()
        }

        // This fixed Kernel Panic on Xiaomi 13 Ultra issue
        val setAmplitude = Reflect.findMethod(
            vibratorController, "setAmplitude", parameterTypes = arrayOf(floatType)
        )
        setAmplitude.intercept { chain ->
            if (needRemap) null else chain.proceed()
        }

        // HyperOS4(Android17) 中 startVibrating 由 startVibrating(long) 变为 startVibrating(long, float)
        val setAmplitudeStep = Reflect.loadClass("com.android.server.vibrator.SetAmplitudeVibratorStep")
        val isNewStartVibrating = ChenUtils.hasMethodSignature(
            setAmplitudeStep, "startVibrating", longType, floatType
        )
        val startVibrating = Reflect.findMethod(
            setAmplitudeStep, "startVibrating",
            parameterTypes = if (isNewStartVibrating) {
                arrayOf(longType, floatType)
            } else {
                arrayOf(longType)
            }
        )
        startVibrating.intercept { chain ->
            // 新旧签名中第 1 个参数均为振动时长
            val millis = chain.args[0] as Long
            needRemap =
                getBoolean(vibratorPrefs, "enable_vibrator_remap", false) && millis < 500

            // HyperOS4(Android17) 振动链路不再经过 VibratorController#on，
            // 重映射改在 SetAmplitudeVibratorStep#startVibrating 内执行；
            // instance 的 vibrator 字段为 HalVibrator，运行时实现是 VintfHalVibrator$DefaultHalVibrator
            if (needRemap) {
                val mappedId = mapMillisRangeToID(millis)
                if (mappedId != -1L) {
                    val instance = chain.thisObject ?: return@intercept chain.proceed()
                    val halVibrator = Reflect.getObjectField(instance, "vibrator")
                    if (halVibrator != null) {
                        val vibration = Reflect.callMethod(instance, "getVibration")
                        val vibrationId = Reflect.getLongField(vibration, "id")
                        // stepId 取 0，与旧路径 legacy 分支保持一致
                        val strength = getRemapStrength()
                        vibratorPerformEffect(halVibrator, mappedId, strength, vibrationId, 0L)
                        return@intercept 0L
                    }
                }
            }
            chain.proceed()
        }

        // HyperOS4(Android17) 的 prebaked 振动链路同样绕过 VibratorController，
        // 且 AOSP 的 PrebakedVibratorStep 被小米重构为 PerformPrebakedVibratorStep
        // （extends AbstractComposedVibratorStep，执行入口为 play()，内部持有
        // VibrationEffect$Composed 并 instance-of PrebakedSegment 后执行）；
        // 特效映射必须在此改写 segment 的 mEffectId 才能生效。
        // 两条路径均探测注册，互不影响：老系统走 startVibrating，HyperOS4 走 play
        val remapSegment: (Any) -> Unit = remapSegment@{ segment ->
            val remapEnabled = getBoolean(vibratorPrefs, "enable_vibrator_remap", false)
            val effectRemapEnabled =
                getBoolean(vibratorEffectPrefs, "enable_vibrator_effect_remap", false)

            // 强度滑条同步写入 PrebakedSegment.mEffectStrength（日常触感几乎全为
            // prebaked 效果，任一震动重映射开关开启时即生效）
            if (remapEnabled || effectRemapEnabled) {
                // 滑条 1-3（弱/标准/强）→ 框架 EFFECT_STRENGTH_LIGHT/MEDIUM/STRONG（0-2）
                val strength = (getInt(vibratorPrefs, "vibrator_remap_strength", 2) - 1)
                    .coerceIn(0, 2)
                runCatching {
                    Reflect.setIntField(segment, "mEffectStrength", strength)
                }
            }

            if (!effectRemapEnabled) {
                return@remapSegment
            }
            initEffectMap()
            val effectId = Reflect.callMethod(segment, "getEffectId") as Int
            if (mEffectMap.containsKey(effectId)) {
                Reflect.setObjectField(segment, "mEffectId", mEffectMap[effectId])
            }
        }
        var prebakedHookRegistered = false

        // 路径1：AOSP 老结构 PrebakedVibratorStep#startVibrating()
        try {
            val prebakedStep = Reflect.loadClass("com.android.server.vibrator.PrebakedVibratorStep")
            if (ChenUtils.hasMethodSignature(prebakedStep, "startVibrating")) {
                val method = Reflect.findMethod(
                    prebakedStep, "startVibrating", parameterTypes = emptyArray()
                )
                method.intercept { chain ->
                    findPrebakedSegment(chain.thisObject)?.let(remapSegment)
                    chain.proceed()
                }
                prebakedHookRegistered = true
            }
        } catch (e: Throwable) {
        }

        // 路径2：HyperOS4 小米重构结构 PerformPrebakedVibratorStep#play()
        if (!prebakedHookRegistered) {
            try {
                val miuiPrebakedStep =
                    Reflect.loadClass("com.android.server.vibrator.PerformPrebakedVibratorStep")
                if (ChenUtils.hasMethodSignature(miuiPrebakedStep, "play")) {
                    val method = Reflect.findMethod(
                        miuiPrebakedStep, "play", parameterTypes = emptyArray<Class<*>>()
                    )
                    method.intercept { chain ->
                        findComposedPrebakedSegments(chain.thisObject).forEach(remapSegment)
                        chain.proceed()
                    }
                    prebakedHookRegistered = true
                }
            } catch (e: Throwable) {
            }
        }
    }

    /**
     * 重映射振动强度为用户可配置项
     * （chen_vibrator_settings#vibrator_remap_strength，范围 1-3，默认 2）。
     * UI 滑条 1-3（弱/标准/强）换算为框架 EFFECT_STRENGTH_LIGHT/MEDIUM/STRONG（0-2），
     * 旧实现直接透传 1-3，"强(3)"为非法强度值会被 HAL 忽略，是"调强度无感"的原因之一。
     *
     * @return 生效的 effectStrength
     */
    private fun getRemapStrength(): Long =
        (getInt(vibratorPrefs, "vibrator_remap_strength", 2) - 1)
            .coerceIn(0, 2).toLong()

    private fun mapMillisRangeToID(millis: Long): Long {
        // Default to VibrationEffect.CLICK；脏配置（非数字）时回落到内置默认值
        fun pref(key: String, def: String): Long =
            getString(vibratorPrefs, key, def)?.toLongOrNull() ?: def.toLong()

        return when (millis) {
            in 1..10 -> pref("map_range_1_10", "5")
            in 11..20 -> pref("map_range_11_20", "7")
            in 21..40 -> pref("map_range_21_40", "8")
            in 41..70 -> pref("map_range_41_70", "3")
            in 71..500 -> pref("map_range_71_500", "1")
            else -> VibrationEffect.EFFECT_CLICK.toLong()
        }
    }

    /**
     * 从 VibratorStep 实例中取出 PrebakedSegment，字段名做防御性探测
     *  （优先 AOSP 标准字段名 segment，失败则按字段类型遍历匹配）。
     *
     * @return PrebakedSegment 实例，探测失败返回 null
     */
    private fun findPrebakedSegment(stepInstance: Any?): Any? {
        if (stepInstance == null) return null
        return try {
            Reflect.getObjectField(stepInstance, "segment")
        } catch (e: Throwable) {
            try {
                stepInstance.javaClass.declaredFields.firstOrNull {
                    it.type == prebakedSegmentClass
                }?.let { field ->
                    field.isAccessible = true
                    field.get(stepInstance)
                }
            } catch (e2: Throwable) {
                null
            }
        }
    }

    /**
     * 从 PerformPrebakedVibratorStep 实例中提取待执行的 PrebakedSegment 列表。
     *  HyperOS4 中该 step 持有 VibrationEffect$Composed（含 segments 列表），
     *  此处沿类继承链探测 Composed 类型字段，取出其中全部 PrebakedSegment。
     *
     * @return PrebakedSegment 实例列表，探测失败返回空列表
     */
    private fun findComposedPrebakedSegments(stepInstance: Any?): List<Any> {
        if (stepInstance == null) return emptyList()
        val result = ArrayList<Any>(4)
        try {
            var clazz: Class<*>? = stepInstance.javaClass
            while (clazz != null) {
                clazz.declaredFields.forEach { field ->
                    if (field.type == composedClass) {
                        field.isAccessible = true
                        val composed = field.get(stepInstance) ?: return@forEach
                        val segments = Reflect.callMethod(composed, "getSegments") as? List<*>
                        segments?.forEach { segment ->
                            if (segment != null && prebakedSegmentClass.isInstance(segment)) {
                                result.add(segment)
                            }
                        }
                    }
                }
                clazz = clazz.superclass
            }
        } catch (e: Throwable) {
        }
        return result
    }

    /** 上次解析所用的配置快照；配置未变化时跳过重解析 */
    @Volatile
    private var mEffectMapSource: Set<String>? = null

    private fun initEffectMap() {
        val set = getStringSet(vibratorEffectPrefs, "chen_vibrator_effect_map_list")
        if (set == mEffectMapSource) return
        mEffectMapSource = set
        val map = HashMap<Int, Int>((set?.size ?: 8).coerceAtLeast(16))
        set?.forEach { str ->
            val parts = str.split(",")
            val from = parts.getOrNull(0)?.toIntOrNull() ?: return@forEach
            val to = parts.getOrNull(1)?.toIntOrNull() ?: return@forEach
            map[from] = to
        }
        mEffectMap = map
    }

    private fun vibratorPerformEffect(
        thiz: Any,
        effectId: Long,
        effectStrength: Long,
        vibrationId: Long,
        stepId: Long
    ) {
        val fastLimit = if (effectId > 5) 40 else 30
        // 用单调时钟：墙钟被校时/改时间会让差值变负，导致节流长时间失效
        val now = SystemClock.elapsedRealtime()
        if (now - mLastPerformEffect < fastLimit) {
            return
        }
        // 时间戳必须在各分支调用前更新：HyperOS4 走下方 on(...,PrebakedSegment) 提前返回，
        // 原实现只在 legacy 分支末尾赋值，导致该分支节流永不生效
        mLastPerformEffect = now

        // HyperOS4(Android17) 的 HalVibrator 运行时实现为 VintfHalVibrator$DefaultHalVibrator，
        // 它没有旧版 VibratorController 的 mNativeWrapper 字段，而是提供
        // on(long vibrationId, long stepId, PrebakedSegment) 入口，
        // 其内部最终调用 IVibrator#perform(effectId, effectStrength)，语义与旧 NativeWrapper#perform 一致
        val hasPrebakedOn = prebakedOnSupportCache.getOrPut(thiz.javaClass) {
            ChenUtils.hasMethodSignature(
                thiz.javaClass, "on", longType, longType, prebakedSegmentClass
            )
        }
        if (hasPrebakedOn) {
            // 参数顺序：effectId, shouldFallback, effectStrength
            val segment =
                prebakedSegmentConstructor.newInstance(effectId.toInt(), false, effectStrength.toInt())
            Reflect.callMethodExact(
                thiz, "on",
                arrayOf<Class<*>?>(longType, longType, prebakedSegmentClass),
                vibrationId, stepId, segment
            )
            return
        }

        val nativeWrapper: Any = Reflect.getObjectField(thiz, "mNativeWrapper")!!

        // HyperOS4(Android17) 的 NativeWrapper#perform 新增了 stepId 参数：
        // 新签名 perform(long, long, long, long)，旧签名 perform(long, long, long)，此处自适应
        val supportStepId = mSupportPerformStepId ?: ChenUtils.hasMethodSignature(
            nativeWrapper.javaClass, "perform", longType, longType, longType, longType
        ).also { mSupportPerformStepId = it }

        if (supportStepId) {
            Reflect.callMethodExact(
                nativeWrapper, "perform", arrayOf<Class<*>?>(
                    longType, longType, longType, longType
                ), effectId, effectStrength, vibrationId, stepId
            )
        } else {
            Reflect.callMethodExact(
                nativeWrapper, "perform", arrayOf<Class<*>?>(
                    longType, longType, longType
                ), effectId, effectStrength, vibrationId
            )
        }
    }

    private fun getBoolean(
        prefs: android.content.SharedPreferences?,
        key: String,
        def: Boolean,
    ): Boolean = XposedRuntime.prefBoolean(prefs, key, def)

    private fun getInt(
        prefs: android.content.SharedPreferences?,
        key: String,
        def: Int,
    ): Int = XposedRuntime.prefInt(prefs, key, def)

    private fun getString(
        prefs: android.content.SharedPreferences?,
        key: String,
        def: String?,
    ): String? = if (def == null) {
        prefs?.getString(key, null)
    } else {
        XposedRuntime.prefString(prefs, key, def)
    }

    private fun getStringSet(
        prefs: android.content.SharedPreferences?,
        key: String,
    ): Set<String>? = prefs?.getStringSet(key, null)
}
