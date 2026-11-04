package moe.chenxy.miuiextra.hooker.entity.framework

import android.os.VibrationEffect
import moe.chenxy.miuiextra.xposed.BaseHooker
import moe.chenxy.miuiextra.xposed.method
import moe.chenxy.miuiextra.xposed.type.FloatType
import moe.chenxy.miuiextra.xposed.type.LongType
import moe.chenxy.miuiextra.xposed.XSharedPreferences
import moe.chenxy.miuiextra.xposed.XposedHelpers
import moe.chenxy.miuiextra.BuildConfig
import moe.chenxy.miuiextra.hooker.entity.SystemHooker
import moe.chenxy.miuiextra.utils.ChenUtils

object VibratorMapHooker : BaseHooker(){
    private val vibratorPrefs =
        XSharedPreferences(BuildConfig.APPLICATION_ID, "chen_vibrator_settings")
    private val vibratorEffectPrefs =
        XSharedPreferences(BuildConfig.APPLICATION_ID, "chen_vibrator_effect_settings")
    private var mLastPerformEffect: Long = 0
    private var mEffectMap = HashMap<Int, Int>()
    private var mFirstInit = true

    /**
     * NativeWrapper#perform 是否支持 stepId 参数（HyperOS4 新增）
     * 为 null 表示尚未探测，避免在振动热路径上重复反射
     */
    private var mSupportPerformStepId: Boolean? = null

    /** android.os.vibrator.PrebakedSegment（隐藏类），HyperOS4 用它触发预置振动效果 */
    private val prebakedSegmentClass by lazy { "android.os.vibrator.PrebakedSegment".toClass() }

    @Volatile
    var needRemap = false
    override fun onHook() {
        // HyperOS4(Android17) 调整了振动相关方法签名，先探测系统实际签名再注册 Hook
        val vibratorController = "com.android.server.vibrator.VibratorController".toClass()
        val prebakedSegmentClass = "android.os.vibrator.PrebakedSegment".toClass()
        // 新签名：on(long vibrationId, long stepId, long milliseconds)
        val isNewVibratorOn =
            ChenUtils.hasMethodSignature(vibratorController, "on", LongType, LongType, LongType)
        // 新签名：on(long vibrationId, long stepId, PrebakedSegment)
        val isNewPrebakedOn =
            ChenUtils.hasMethodSignature(
                vibratorController, "on", LongType, LongType, prebakedSegmentClass
            )

        vibratorController.apply {
            // Hook for Normal Vibrator Remap
            // 旧签名：on(long milliseconds, long vibrationId)
            method {
                name = "on"
                if (isNewVibratorOn) param(LongType, LongType, LongType)
                else param(LongType, LongType)
            }.hook {
                before {
                    // 新签名中 milliseconds 为第 3 个参数，第 1、2 个参数分别为 vibrationId、stepId
                    val millis =
                        if (isNewVibratorOn) this.args[2] as Long else this.args[0] as Long
                    val vibrationId =
                        if (isNewVibratorOn) this.args[0] as Long else this.args[1] as Long
                    val stepId = if (isNewVibratorOn) this.args[1] as Long else 0L
                    vibratorPrefs.reload()
                    needRemap =
                        vibratorPrefs.getBoolean("enable_vibrator_remap", false) && millis < 500

                    if (needRemap) {
                        val id = mapMillisRangeToID(millis)
                        if (id != -1L) {
                            vibratorPerformEffect(this.instance, id, getRemapStrength(), vibrationId, stepId)
                            this.result = 0L
                        }
                    }
                }
            }

            // Remap Prebaked Vibrate
            // 旧签名：on(PrebakedSegment, long)
            method {
                name = "on"
                if (isNewPrebakedOn) param(LongType, LongType, prebakedSegmentClass)
                else param(prebakedSegmentClass, LongType)
            }.hook {
                before {
                    initEffectMap()
                    if (vibratorEffectPrefs.getBoolean("enable_vibrator_effect_remap", false)) {
                        // TODO: [修改] 新签名中 PrebakedSegment 为第 3 个参数
                        val mPrebakedSegment =
                            if (isNewPrebakedOn) this.args[2] else this.args[0]
                        val effectId =
                            XposedHelpers.callMethod(mPrebakedSegment, "getEffectId") as Int

                        if (mEffectMap.containsKey(effectId)) {
                            // TODO: [修改] PrebakedSegment 为可变对象，直接改写其 mEffectId 字段即可，无需回写 args
                            XposedHelpers.setObjectField(
                                mPrebakedSegment,
                                "mEffectId",
                                mEffectMap[effectId]
                            )
                        }
                    }
                }
            }

            // This fixed Kernel Panic on Xiaomi 13 Ultra issue
            method {
                name = "setAmplitude"
                param(FloatType)
            }.hook {
                before {
                    if (needRemap) {
                        this.result = null
                    }
                }
            }
        }

        // TODO: [修改] HyperOS4(Android17) 中 startVibrating 由 startVibrating(long) 变为 startVibrating(long, float)
        val setAmplitudeStep = "com.android.server.vibrator.SetAmplitudeVibratorStep".toClass()
        val isNewStartVibrating =
            ChenUtils.hasMethodSignature(setAmplitudeStep, "startVibrating", LongType, FloatType)
        setAmplitudeStep.method {
            name = "startVibrating"
            if (isNewStartVibrating) param(LongType, FloatType) else param(LongType)
        }.hook {
            before {
                // 新旧签名中第 1 个参数均为振动时长
                val millis = this.args[0] as Long
                if (vibratorPrefs.hasFileChanged()) {
                    vibratorPrefs.reload()
                }
                needRemap =
                    vibratorPrefs.getBoolean("enable_vibrator_remap", false) && millis < 500

                // HyperOS4(Android17) 振动链路不再经过 VibratorController#on，
                // 重映射改在 SetAmplitudeVibratorStep#startVibrating 内执行；
                // instance 的 vibrator 字段为 HalVibrator，运行时实现是 VintfHalVibrator$DefaultHalVibrator
                if (needRemap) {
                    val mappedId = mapMillisRangeToID(millis)
                    if (mappedId != -1L) {
                        val halVibrator = XposedHelpers.getObjectField(this.instance, "vibrator")
                        if (halVibrator != null) {
                            val vibration = XposedHelpers.callMethod(this.instance, "getVibration")
                            val vibrationId = XposedHelpers.getLongField(vibration, "id")
                            // stepId 取 0，与旧路径 legacy 分支保持一致
                            val strength = getRemapStrength()
                            vibratorPerformEffect(halVibrator, mappedId, strength, vibrationId, 0L)
                            this.result = 0L
                        }
                    }
                }
            }
        }

        // HyperOS4(Android17) 的 prebaked 振动链路同样绕过 VibratorController，
        // 且 AOSP 的 PrebakedVibratorStep 被小米重构为 PerformPrebakedVibratorStep
        // （extends AbstractComposedVibratorStep，执行入口为 play()，内部持有
        // VibrationEffect$Composed 并 instance-of PrebakedSegment 后执行）；
        // 特效映射必须在此改写 segment 的 mEffectId 才能生效。
        // 两条路径均探测注册，互不影响：老系统走 startVibrating，HyperOS4 走 play
        val remapSegment: (Any) -> Unit = remapSegment@{ segment ->
            initEffectMap()
            if (vibratorPrefs.hasFileChanged()) {
                vibratorPrefs.reload()
            }
            val remapEnabled = vibratorPrefs.getBoolean("enable_vibrator_remap", false)
            val effectRemapEnabled =
                vibratorEffectPrefs.getBoolean("enable_vibrator_effect_remap", false)

            // 强度滑条同步写入 PrebakedSegment.mEffectStrength（日常触感几乎全为
            // prebaked 效果，任一震动重映射开关开启时即生效）
            if (remapEnabled || effectRemapEnabled) {
                // 滑条 1-3（弱/标准/强）→ 框架 EFFECT_STRENGTH_LIGHT/MEDIUM/STRONG（0-2）
                val strength = (vibratorPrefs.getInt("vibrator_remap_strength", 2) - 1)
                    .coerceIn(0, 2)
                runCatching {
                    XposedHelpers.setIntField(segment, "mEffectStrength", strength)
                }
            }

            if (!effectRemapEnabled) {
                return@remapSegment
            }
            val effectId = XposedHelpers.callMethod(segment, "getEffectId") as Int
            if (mEffectMap.containsKey(effectId)) {
                XposedHelpers.setObjectField(segment, "mEffectId", mEffectMap[effectId])
            }
        }
        var prebakedHookRegistered = false

        // 路径1：AOSP 老结构 PrebakedVibratorStep#startVibrating()
        try {
            val prebakedStep = "com.android.server.vibrator.PrebakedVibratorStep".toClass()
            if (ChenUtils.hasMethodSignature(prebakedStep, "startVibrating")) {
                prebakedStep.method {
                    name = "startVibrating"
                    emptyParam()
                }.hook {
                    before {
                        findPrebakedSegment(this.instance)?.let(remapSegment)
                    }
                }
                prebakedHookRegistered = true
            }
        } catch (e: Throwable) {
        }

        // 路径2：HyperOS4 小米重构结构 PerformPrebakedVibratorStep#play()
        if (!prebakedHookRegistered) {
            try {
                val miuiPrebakedStep =
                    "com.android.server.vibrator.PerformPrebakedVibratorStep".toClass()
                if (ChenUtils.hasMethodSignature(miuiPrebakedStep, "play")) {
                    miuiPrebakedStep.method {
                        name = "play"
                        emptyParam()
                    }.hook {
                        before {
                            findComposedPrebakedSegments(this.instance).forEach(remapSegment)
                        }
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
    private fun getRemapStrength(): Long {
        vibratorPrefs.reload()
        return (vibratorPrefs.getInt("vibrator_remap_strength", 2) - 1)
            .coerceIn(0, 2).toLong()
    }

    private fun mapMillisRangeToID(millis: Long): Long {
        // Default to VibrationEffect.CLICK
        return when (millis) {
            in 1..10 -> vibratorPrefs.getString("map_range_1_10", "5")!!.toLong()
            in 11..20 -> vibratorPrefs.getString("map_range_11_20", "7")!!.toLong()
            in 21..40 -> vibratorPrefs.getString("map_range_21_40", "8")!!.toLong()
            in 41..70 -> vibratorPrefs.getString("map_range_41_70", "3")!!.toLong()
            in 71..500 -> vibratorPrefs.getString("map_range_71_500", "1")!!.toLong()
            else -> VibrationEffect.EFFECT_CLICK.toLong()
        }
    }

    /**
     * MODIFIED: 从 VibratorStep 实例中取出 PrebakedSegment，字段名做防御性探测
     *  （优先 AOSP 标准字段名 segment，失败则按字段类型遍历匹配）。
     *
     * @return PrebakedSegment 实例，探测失败返回 null
     */
    private fun findPrebakedSegment(stepInstance: Any): Any? {
        return try {
            XposedHelpers.getObjectField(stepInstance, "segment")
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
     * MODIFIED: 从 PerformPrebakedVibratorStep 实例中提取待执行的 PrebakedSegment 列表。
     *  HyperOS4 中该 step 持有 VibrationEffect$Composed（含 segments 列表），
     *  此处沿类继承链探测 Composed 类型字段，取出其中全部 PrebakedSegment。
     *
     * @return PrebakedSegment 实例列表，探测失败返回空列表
     */
    private fun findComposedPrebakedSegments(stepInstance: Any): List<Any> {
        val result = ArrayList<Any>(4)
        try {
            val composedClass = "android.os.VibrationEffect\$Composed".toClass()
            var clazz: Class<*>? = stepInstance.javaClass
            while (clazz != null) {
                clazz.declaredFields.forEach { field ->
                    if (field.type == composedClass) {
                        field.isAccessible = true
                        val composed = field.get(stepInstance) ?: return@forEach
                        val segments =
                            XposedHelpers.callMethod(composed, "getSegments") as? List<*>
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

    private fun initEffectMap() {
        if (vibratorEffectPrefs.hasFileChanged() || mFirstInit) {
            vibratorEffectPrefs.reload()
            mEffectMap.clear()
            val set = vibratorEffectPrefs.getStringSet("chen_vibrator_effect_map_list", null)
            if (set != null) {
                for (str in set) {
                    val arr = str.split(",")
                    mEffectMap[arr[0].toInt()] = arr[1].toInt()
                }
            }
            mFirstInit = false
        }
    }

    private fun vibratorPerformEffect(
        thiz: Any,
        effectId: Long,
        effectStrength: Long,
        vibrationId: Long,
        stepId: Long
    ) {
        val fastLimit = if (effectId > 5) 40 else 30
        if (System.currentTimeMillis() - mLastPerformEffect < fastLimit) {
            return
        }

        val longClass = Long::class.javaPrimitiveType!!

        // HyperOS4(Android17) 的 HalVibrator 运行时实现为 VintfHalVibrator$DefaultHalVibrator，
        // 它没有旧版 VibratorController 的 mNativeWrapper 字段，而是提供
        // on(long vibrationId, long stepId, PrebakedSegment) 入口，
        // 其内部最终调用 IVibrator#perform(effectId, effectStrength)，语义与旧 NativeWrapper#perform 一致
        if (ChenUtils.hasMethodSignature(thiz.javaClass, "on", longClass, longClass, prebakedSegmentClass)) {
            val segmentConstructor = prebakedSegmentClass.getDeclaredConstructor(
                Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, Int::class.javaPrimitiveType
            ).apply { isAccessible = true }
            // 参数顺序：effectId, shouldFallback, effectStrength
            val segment = segmentConstructor.newInstance(effectId.toInt(), false, effectStrength.toInt())
            XposedHelpers.callMethod(
                thiz, "on",
                arrayOf<Class<*>?>(longClass, longClass, prebakedSegmentClass),
                vibrationId, stepId, segment
            )
            return
        }

        val nativeWrapper: Any = XposedHelpers.getObjectField(
            thiz,
            "mNativeWrapper"
        )!!

        // HyperOS4(Android17) 的 NativeWrapper#perform 新增了 stepId 参数：
        // 新签名 perform(long, long, long, long)，旧签名 perform(long, long, long)，此处自适应
        val supportStepId = mSupportPerformStepId ?: ChenUtils.hasMethodSignature(
            nativeWrapper.javaClass, "perform", longClass, longClass, longClass, longClass
        ).also { mSupportPerformStepId = it }

        if (supportStepId) {
            XposedHelpers.callMethod(
                nativeWrapper, "perform", arrayOf<Class<*>?>(
                    longClass, longClass, longClass, longClass
                ), effectId, effectStrength, vibrationId, stepId
            )
        } else {
            XposedHelpers.callMethod(
                nativeWrapper, "perform", arrayOf<Class<*>?>(
                    longClass, longClass, longClass
                ), effectId, effectStrength, vibrationId
            )
        }
        mLastPerformEffect = System.currentTimeMillis()
    }
}