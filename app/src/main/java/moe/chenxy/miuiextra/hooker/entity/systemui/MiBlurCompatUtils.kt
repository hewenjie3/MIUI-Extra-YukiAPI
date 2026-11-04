package moe.chenxy.miuiextra.hooker.entity.systemui

import android.view.View
import com.highcapable.yukihookapi.hook.factory.toClassOrNull
import com.highcapable.yukihookapi.hook.type.android.ContextClass
import de.robv.android.xposed.XposedHelpers
import moe.chenxy.miuiextra.hooker.entity.systemui.MiBlurCompatUtils.isSupportMiBlur
import moe.chenxy.miuiextra.hooker.entity.systemui.StatusBarBlurUtilsHooker.toClass
import moe.chenxy.miuiextra.utils.ChenUtils

object MiBlurCompatUtils {
    var classLoader: ClassLoader? = null
    @JvmStatic
    fun View.setPassWindowBlurEnabledCompat(enable: Boolean) =
        "com.miui.systemui.util.MiBlurCompat".toClassOrNull(classLoader)?.let {
            XposedHelpers.callStaticMethod(
                it, "setPassWindowBlurEnabledCompat", this, enable
            )
        }

    @JvmStatic
    fun View.getPassWindowBlurEnabled() =
        XposedHelpers.callMethod(this, "getPassWindowBlurEnabled") as Boolean


    @JvmStatic
    fun View.setMiBackgroundBlurModeCompat(mode: Int) = XposedHelpers.callMethod(
        this, "setMiBackgroundBlurMode", mode)

    @JvmStatic
    fun View.getMiBackgroundBlurModeCompat() : Int = XposedHelpers.callMethod(
        this, "getMiBackgroundBlurMode") as Int

    @JvmStatic
    fun View.setMiBackgroundBlurRadius(radius: Int) =
        XposedHelpers.callMethod(this, "setMiBackgroundBlurRadius", radius)

    @JvmStatic
    fun View.setMiViewBlurMode(mode: Int) =
        XposedHelpers.callMethod(this, "setMiViewBlurMode", mode)

    @JvmStatic
    fun View.isSupportMiBlur() =
        "com.miui.systemui.util.MiBlurCompat".toClassOrNull(classLoader)?.let {
            XposedHelpers.callStaticMethod(
                it,
                "getBackgroundBlurOpened",
                this.context
            ) as Boolean
        } ?: false

    /** 应用系统材质（0=NONE，1=柔光玻璃/材质渲染）。 */
    @JvmStatic
    fun View.setMiViewMaterialTypeCompat(type: Int) {
        "com.miui.systemui.util.MiGlassCompat".toClassOrNull(classLoader)?.let {
            XposedHelpers.callStaticMethod(it, "setMiViewMaterialTypeCompat", type, this)
        }
    }

    /** 设置柔光玻璃参数（系统 notification_glass_params_* 数组，共 42 项）。 */
    @JvmStatic
    fun View.setMiGlassCompat(params: FloatArray) {
        "com.miui.systemui.util.MiGlassCompat".toClassOrNull(classLoader)?.let {
            XposedHelpers.callStaticMethod(it, "setMiGlassCompat", this, params)
        }
    }

    /** 设置柔光玻璃的大/小模糊半径。 */
    @JvmStatic
    fun View.setMiGlassBlurRadiusCompat(smallRadius: Int, bigRadius: Int) {
        "com.miui.systemui.util.MiGlassCompat".toClassOrNull(classLoader)?.let {
            XposedHelpers.callStaticMethod(it, "setMiGlassBlurRadius", this, smallRadius, bigRadius)
        }
    }

    /** 设置 View 的模糊模式（柔光玻璃链路会用到）。 */
    @JvmStatic
    fun View.setMiViewBlurModeCompat(mode: Int) {
        "com.miui.systemui.util.MiBlurCompat".toClassOrNull(classLoader)?.let {
            XposedHelpers.callStaticMethod(it, "setMiViewBlurModeCompat", mode, this)
        }
    }

    /** 清除背景混合色，恢复普通背景。 */
    @JvmStatic
    fun View.clearMiBackgroundBlendColorCompat() {
        "com.miui.systemui.util.MiBlurCompat".toClassOrNull(classLoader)?.let {
            XposedHelpers.callStaticMethod(it, "clearMiBackgroundBlendColorCompat", this)
        }
    }
}