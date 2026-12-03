package moe.chenxy.miuiextra.anydoor.capture

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.hardware.HardwareBuffer
import android.os.OutcomeReceiver
import android.util.Log
import java.lang.reflect.Proxy
import java.util.concurrent.Executor
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * SystemUI 进程内的抓屏执行器。
 *
 * 走公开 API [android.window.ScreenCapture#capture]：WindowManagerService 侧仅校验
 * `android.permission.READ_FRAME_BUFFER`（已实测本机 SystemUI 持有该权限），
 * 抓屏由 system_server 完成，SystemUI 只发起请求并接收 HardwareBuffer。
 *
 * 全链路反射 + `runCatching`，失败只返回 null，绝不向 SystemUI 抛异常。
 *
 * @author Art_Chen
 * @since 2026-12-02
 */
object AnyDoorScreenCapture {

    private const val TAG = "Art_Chen"
    private const val DISPLAY_ID_DEFAULT = 0
    private const val PIXEL_FORMAT_RGBA_8888 = 1
    private const val TIMEOUT_MS = 1500L

    /**
     * 抓取默认显示器当前内容。
     *
     * @param classLoader SystemUI 进程的 ClassLoader，用于解析 framework 类
     * @return 与屏幕同尺寸的 ARGB_8888 位图；失败返回 null
     */
    fun captureDisplay(classLoader: ClassLoader): Bitmap? = runCatching {
        val resultHolder = arrayOfNulls<Any>(1)
        val latch = CountDownLatch(1)
        val onResult: (Any?) -> Unit = {
            resultHolder[0] = it
            latch.countDown()
        }
        val outcomeReceiver = newOutcomeReceiver(classLoader, onResult) { latch.countDown() }
        val executor = Executor { it.run() }
        buildParams(classLoader)?.let { params ->
            val screenCaptureClass = Class.forName("android.window.ScreenCapture", false, classLoader)
            val paramsClass = Class.forName(
                "android.window.ScreenCapture\$ScreenCaptureParams", false, classLoader
            )
            val outcomeClass = Class.forName("android.os.OutcomeReceiver", false, classLoader)
            val method = screenCaptureClass.getMethod(
                "capture", paramsClass, Executor::class.java, outcomeClass
            )
            method.invoke(null, params, executor, outcomeReceiver)
        }
        if (!latch.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            Log.w(TAG, "[AnyDoor] capture timeout ${TIMEOUT_MS}ms")
            return null
        }
        val result = resultHolder[0] ?: return null
        toBitmap(result)
    }.onFailure { Log.w(TAG, "[AnyDoor] captureDisplay failed", it) }.getOrNull()

    /** 反射构造 ScreenCaptureParams：默认显示器、RGBA_8888、不含系统浮层 */
    private fun buildParams(classLoader: ClassLoader): Any? = runCatching {
        val builderClass = Class.forName(
            "android.window.ScreenCapture\$ScreenCaptureParams\$Builder", false, classLoader
        )
        val builder = builderClass
            .getConstructor(Int::class.javaPrimitiveType)
            .newInstance(DISPLAY_ID_DEFAULT)
        builderClass.getMethod("setPixelFormat", Int::class.javaPrimitiveType)
            .invoke(builder, PIXEL_FORMAT_RGBA_8888)
        builderClass.getMethod("build").invoke(builder)
    }.getOrNull()

    /** 用动态代理实现 OutcomeReceiver 接口，避免直接依赖其泛型签名 */
    private fun newOutcomeReceiver(
        classLoader: ClassLoader,
        onResult: (Any?) -> Unit,
        onError: () -> Unit,
    ): Any {
        val outcomeClass = Class.forName("android.os.OutcomeReceiver", false, classLoader)
        return Proxy.newProxyInstance(classLoader, arrayOf(outcomeClass)) { _, method, args ->
            when (method.name) {
                "onResult" -> onResult(args?.getOrNull(0))
                "onError" -> {
                    Log.w(TAG, "[AnyDoor] capture error: ${args?.getOrNull(0)}")
                    onError()
                }
            }
            null
        }
    }

    /** ScreenCaptureResult → Bitmap：取 HardwareBuffer 包一层后复制为 ARGB_8888 */
    private fun toBitmap(result: Any): Bitmap? {
        var hardwareBuffer: HardwareBuffer? = null
        return runCatching {
            val buffer = result.javaClass.getMethod("getHardwareBuffer").invoke(result) as? HardwareBuffer
                ?: return null
            hardwareBuffer = buffer
            val colorSpace = runCatching {
                result.javaClass.getMethod("getColorSpace").invoke(result) as? ColorSpace
            }.getOrNull()
            val wrapped = Bitmap.wrapHardwareBuffer(buffer, colorSpace) ?: return null
            wrapped.copy(Bitmap.Config.ARGB_8888, false)
        }.onFailure { Log.w(TAG, "[AnyDoor] toBitmap failed", it) }
            .getOrNull()
            .also { runCatching { hardwareBuffer?.close() } }
    }
}