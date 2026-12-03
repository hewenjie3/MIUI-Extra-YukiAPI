package moe.chenxy.miuiextra.hooker.media

import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.util.Log
import android.widget.ImageView
import moe.chenxy.miuiextra.data.prefs.AnyDoorSettings
import moe.chenxy.miuiextra.xposed.XposedRuntime
import moe.chenxy.miuiextra.xposed.intercept

/**
 * 通道 ②：视图对象反射（主力采集通道）。
 *
 * 只 hook 基类 [ImageView] 的四个 setter，不区分具体子类——实测一个父类 hook 可同时命中
 * `AppCompatImageView` / `TintImageView` 等全部子类，这是「不逐应用适配」的技术基础。
 *
 * 全部回调 `runCatching`，任何异常都不影响宿主应用。
 *
 * @author Art_Chen
 * @since 2026-12-02
 */
object AnyDoorImageHooker {

    private const val TAG = "Art_Chen"

    private var installed = false

    fun onHook() {
        if (installed) return
        installed = true
        hookSetter("setImageDrawable", arrayOf(android.graphics.drawable.Drawable::class.java))
        hookSetter("setImageBitmap", arrayOf(android.graphics.Bitmap::class.java))
        hookSetter("setImageURI", arrayOf(Uri::class.java))
        hookSetter("setImageResource", arrayOf(Int::class.javaPrimitiveType!!))
        Log.i(TAG, "[AnyDoor] ImageView hookers installed")
    }

    private fun hookSetter(name: String, paramTypes: Array<Class<*>>) {
        runCatching {
            val method = ImageView::class.java.getDeclaredMethod(name, *paramTypes)
            method.intercept { chain ->
                val result = chain.proceed()
                runCatching { collect(chain.thisObject as? ImageView, chain.getArg(0)) }
                result
            }
        }.onFailure { Log.w(TAG, "[AnyDoor] hook ImageView#$name failed", it) }
    }

    /** 从 setter 入参或调用后的 drawable 取位图并登记候选 */
    private fun collect(view: ImageView?, arg: Any?) {
        if (view == null) return
        val bitmap = when (arg) {
            is android.graphics.Bitmap -> arg
            is android.graphics.drawable.BitmapDrawable -> arg.bitmap
            else -> (view.drawable as? BitmapDrawable)?.bitmap
        } ?: return
        val minSize = XposedRuntime.prefInt(
            AnyDoorSettings.PREFS_MAIN,
            AnyDoorSettings.KEY_MIN_SIZE_PX,
            AnyDoorSettings.DEFAULT_MIN_SIZE_PX,
        )
        AnyDoorMediaRepo.registerView(bitmap, view, minSize)
    }
}