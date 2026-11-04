package moe.chenxy.miuiextra.hooker.entity.systemui

import android.view.SurfaceControl
import android.view.View
import com.highcapable.yukihookapi.hook.entity.YukiBaseHooker
import com.highcapable.yukihookapi.hook.factory.method
import com.highcapable.yukihookapi.hook.factory.toClassOrNull
import com.highcapable.yukihookapi.hook.type.android.ViewClass
import com.highcapable.yukihookapi.hook.type.java.FloatType
import com.highcapable.yukihookapi.hook.type.java.IntType
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedHelpers
import moe.chenxy.miuiextra.BuildConfig

val mainPrefs = XSharedPreferences(BuildConfig.APPLICATION_ID, "chen_main_settings")
val useBlurScale = mainPrefs.getBoolean("use_blur_scale_effect", false)
val disableMiBlur = mainPrefs.getBoolean("force_disable_mi_blur_effect", false)
val blurScaleVal = mainPrefs.getInt("blur_scale_val", 7)

object StatusBarBlurUtilsHooker : YukiBaseHooker() {

    override fun onHook() {
        // Do Blur Scale when apply Blur
        if (useBlurScale) {
            "com.android.systemui.statusbar.BlurUtils".toClass().apply {
                method {
                    name = "applyBlur"
                    // HyperOS4(Android17) 已简化为 applyBlur(ViewRootImpl, int)，
                    // 历史签名为 applyBlur(ViewRootImpl, int, boolean)
                    param("android.view.ViewRootImpl", IntType)
                }.hook {
                    before {
                        val viewRootImpl = this.args[0] ?: return@before
                        val surfaceControl = XposedHelpers.callMethod(
                            viewRootImpl,
                            "getSurfaceControl"
                        ) as SurfaceControl

                        if (surfaceControl.isValid) {
                            val transaction =
                                method { name = "createTransaction" }.get(this.instance)
                                    .invoke<SurfaceControl.Transaction>()
                            try {
                                if (method { name = "supportsBlursOnWindows" }.get(this.instance)
                                        .invoke<Any>() as Boolean
                                ) {
                                    val ratioOfBlurRadius =
                                        method { name = "ratioOfBlurRadius" }.get(this.instance)
                                    val ratio = ratioOfBlurRadius.invoke<Float>(this.args[1])
                                    XposedHelpers.callMethod(
                                        transaction,
                                        "setBlurScaleRatio",
                                        surfaceControl,
                                        ratio!! / (10 - blurScaleVal)
                                    )
                                    transaction?.apply()
                                    transaction?.close()
                                }
                            } catch (e: Exception) {
                                e.printStackTrace()
                            }
                        }
                    }
                }
            }
        }

        // HyperOS4(Android17) 已不存在 BlurUtilsExt#applyBlur(float, View)：
        // 模糊缩放改在 MiBlurCompat#setMiBackgroundBlurScaleRatioCompat(float, View) 上直接覆盖缩放比例；
        // 禁用混色改在 MiBlurCompat#setMiBackgroundBlendColors(View, int[], float) 上把混色数组置成全透明
        if (useBlurScale && !disableMiBlur) {
            "com.miui.systemui.util.MiBlurCompat".toClass().method {
                name = "setMiBackgroundBlurScaleRatioCompat"
                param(FloatType, ViewClass)
            }.hook {
                before {
                    val blurRatio = this.args[0] as Float
                    this.args[0] = blurRatio / (15 - blurScaleVal)
                }
            }
        }

        if (disableMiBlur) {
            "com.miui.systemui.util.MiBlurCompat".toClass().method {
                name = "setMiBackgroundBlendColors"
                param(ViewClass, IntArray::class.java, FloatType)
            }.hook {
                before {
                    val colors = this.args[1] as? IntArray ?: return@before
                    // 全透明混色 = 不混色
                    this.args[1] = IntArray(colors.size)
                }
            }
        }
    }

    object ControlCenterWindowViewHooker : YukiBaseHooker() {
        override fun onHook() {
            if (disableMiBlur) {
                "miui.systemui.controlcenter.windowview.ControlCenterWindowViewController".toClass()
                    .method {
                        name = "getThemeRes"
                    }.hook {
                    val classicCCStyleID = XposedHelpers.getStaticIntField(
                        "miui.systemui.controlcenter.R\$style".toClass(),
                        "ControlCenter"
                    )
                    replaceTo(classicCCStyleID)
                }
            }
        }

    }
}
