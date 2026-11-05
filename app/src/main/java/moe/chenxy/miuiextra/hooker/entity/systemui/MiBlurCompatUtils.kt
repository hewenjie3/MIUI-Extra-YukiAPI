package moe.chenxy.miuiextra.hooker.entity.systemui

import android.view.View
import moe.chenxy.miuiextra.xposed.Reflect

object MiBlurCompatUtils {
    var classLoader: ClassLoader? = null

    @JvmStatic
    fun View.setPassWindowBlurEnabledCompat(enable: Boolean) =
        Reflect.loadClassOrNull("com.miui.systemui.util.MiBlurCompat", classLoader)?.let {
            Reflect.callStaticMethod(
                it, "setPassWindowBlurEnabledCompat", this, enable
            )
        }

    @JvmStatic
    fun View.getPassWindowBlurEnabled() =
        Reflect.callMethod(this, "getPassWindowBlurEnabled") as Boolean


    @JvmStatic
    fun View.setMiBackgroundBlurModeCompat(mode: Int) = Reflect.callMethod(
        this, "setMiBackgroundBlurMode", mode)

    @JvmStatic
    fun View.getMiBackgroundBlurModeCompat(): Int = Reflect.callMethod(
        this, "getMiBackgroundBlurMode") as Int

    @JvmStatic
    fun View.setMiBackgroundBlurRadius(radius: Int) =
        Reflect.callMethod(this, "setMiBackgroundBlurRadius", radius)

    @JvmStatic
    fun View.setMiViewBlurMode(mode: Int) =
        Reflect.callMethod(this, "setMiViewBlurMode", mode)

    @JvmStatic
    fun View.isSupportMiBlur() =
        Reflect.loadClassOrNull("com.miui.systemui.util.MiBlurCompat", classLoader)?.let {
            Reflect.callStaticMethod(
                it,
                "getBackgroundBlurOpened",
                this.context
            ) as Boolean
        } ?: false

    /** 应用系统材质（0=NONE，1=柔光玻璃/材质渲染）。 */
    @JvmStatic
    fun View.setMiViewMaterialTypeCompat(type: Int) {
        Reflect.loadClassOrNull("com.miui.systemui.util.MiGlassCompat", classLoader)?.let {
            Reflect.callStaticMethod(it, "setMiViewMaterialTypeCompat", type, this)
        }
    }

    /** 设置柔光玻璃参数（系统 notification_glass_params_* 数组，共 42 项）。 */
    @JvmStatic
    fun View.setMiGlassCompat(params: FloatArray) {
        Reflect.loadClassOrNull("com.miui.systemui.util.MiGlassCompat", classLoader)?.let {
            Reflect.callStaticMethod(it, "setMiGlassCompat", this, params)
        }
    }

    /** 设置柔光玻璃的大/小模糊半径。 */
    @JvmStatic
    fun View.setMiGlassBlurRadiusCompat(smallRadius: Int, bigRadius: Int) {
        Reflect.loadClassOrNull("com.miui.systemui.util.MiGlassCompat", classLoader)?.let {
            Reflect.callStaticMethod(it, "setMiGlassBlurRadius", this, smallRadius, bigRadius)
        }
    }

    /** 设置 View 的模糊模式（柔光玻璃链路会用到）。 */
    @JvmStatic
    fun View.setMiViewBlurModeCompat(mode: Int) {
        Reflect.loadClassOrNull("com.miui.systemui.util.MiBlurCompat", classLoader)?.let {
            Reflect.callStaticMethod(it, "setMiViewBlurModeCompat", mode, this)
        }
    }

    /** 清除背景混合色，恢复普通背景。 */
    @JvmStatic
    fun View.clearMiBackgroundBlendColorCompat() {
        Reflect.loadClassOrNull("com.miui.systemui.util.MiBlurCompat", classLoader)?.let {
            Reflect.callStaticMethod(it, "clearMiBackgroundBlendColorCompat", this)
        }
    }
}
