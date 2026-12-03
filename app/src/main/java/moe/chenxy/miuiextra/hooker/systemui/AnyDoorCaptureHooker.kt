package moe.chenxy.miuiextra.hooker.systemui

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import moe.chenxy.miuiextra.anydoor.AnyDoorHandshake
import moe.chenxy.miuiextra.anydoor.IAnyDoorBridge
import moe.chenxy.miuiextra.anydoor.capture.AnyDoorScreenCapture
import moe.chenxy.miuiextra.data.prefs.AnyDoorSettings
import moe.chenxy.miuiextra.xposed.XposedRuntime
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 任意门抓屏中继（SystemUI 落点，G1 已实测通过）。
 *
 * 收到带 token 的抓屏请求后，在 SystemUI 内调用 [AnyDoorScreenCapture] 抓取当前显示，
 * 落盘为 PNG 并以 `ParcelFileDescriptor` 回传给模块 App 的桥接服务（规避 Binder 1MB 限制）。
 * 全链路 `runCatching`，任何失败只记录日志、不抛异常，绝不拖挂 SystemUI。
 *
 * @author Art_Chen
 * @since 2026-12-02
 */
object AnyDoorCaptureHooker {

    private const val TAG = "Art_Chen"
    private const val BRIDGE_PACKAGE = "moe.chenxy.miuiextra"
    private const val BRIDGE_CLASS = "moe.chenxy.miuiextra.service.AnyDoorBridgeService"
    private const val CAPTURE_DIR = "anydoor"
    private const val CAPTURE_FILE = "capture.png"
    private const val CONTEXT_RETRY_MS = 500L
    private const val ATTEMPT_MAX = 10
    private const val BIND_TIMEOUT_MS = 1200L

    /** 抓屏请求广播的发送权限：模块 App 定义并持有，第三方应用无法触发抓屏 */
    private const val CAPTURE_PERMISSION = "moe.chenxy.miuiextra.permission.ANYDOOR_CAPTURE"

    private var registered = false

    private var retrying = false

    /** 必须强引用：AMS 只持接收器的弱引用，注册后若被 GC，广播会显示已投递但 onReceive 不执行 */
    private var receiver: BroadcastReceiver? = null

    fun onHook() {
        // 总开关关闭：不安装请求接收器，SystemUI 内零额外开销
        val enabled = XposedRuntime.prefBoolean(
            AnyDoorSettings.PREFS_MAIN, AnyDoorSettings.KEY_ENABLED, AnyDoorSettings.DEFAULT_ENABLED
        )
        if (!enabled) {
            Log.i(TAG, "[AnyDoor] capture hooker skipped: disabled")
            return
        }
        if (registered || retrying) return
        retrying = true
        registerWithRetry(ATTEMPT_MAX)
    }

    /** onPackageReady 阶段 Application 可能尚未创建，按短间隔重试直到拿到 Context */
    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun registerWithRetry(remainAttempts: Int) {
        val context = currentApplication()
        if (context == null) {
            if (remainAttempts <= 0) {
                retrying = false
                Log.w(TAG, "[AnyDoor] capture hooker: no application context")
                return
            }
            Handler(Looper.getMainLooper())
                .postDelayed({ registerWithRetry(remainAttempts - 1) }, CONTEXT_RETRY_MS)
            return
        }
        retrying = false
        runCatching {
            val hookReceiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    if (intent?.action != AnyDoorHandshake.ACTION_CAPTURE_REQUEST) return
                    val app = ctx ?: context
                    // MIUI 会把定向发给 SystemUI 的广播 extras 剥离（Bundle[{STRIPPED=1}]），无法依赖 intent 里的 token；
                    // 注册时已用签名级权限限制发送方，这里再用远程 prefs 的安装级 token 做二次校验
                    val token = runCatching {
                        XposedRuntime.prefString(
                            AnyDoorSettings.PREFS_MAIN, AnyDoorSettings.KEY_BRIDGE_TOKEN, ""
                        )
                    }.getOrDefault("")
                    if (token.isEmpty()) {
                        Log.w(TAG, "[AnyDoor] capture rejected: empty token")
                        return
                    }
                    Thread({ captureAndRelay(app, token) }, "anydoor-capture").start()
                }
            }
            val filter = IntentFilter(AnyDoorHandshake.ACTION_CAPTURE_REQUEST)
            // 必须显式声明 RECEIVER_EXPORTED：Android 14+ 对 targetSdk 34+ 的跨应用广播会在入队阶段丢弃未导出接收器
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(
                    hookReceiver, filter, CAPTURE_PERMISSION, null, Context.RECEIVER_EXPORTED
                )
            } else {
                context.registerReceiver(hookReceiver, filter, CAPTURE_PERMISSION, null)
            }
            receiver = hookReceiver
            registered = true
            Log.i(TAG, "[AnyDoor] capture hooker installed")
        }.onFailure { Log.w(TAG, "[AnyDoor] capture hooker install failed", it) }
    }

    private fun captureAndRelay(context: Context, token: String) {
        if (!tokenValid(token)) {
            Log.w(TAG, "[AnyDoor] capture rejected: token mismatch")
            return
        }
        val bitmap = AnyDoorScreenCapture.captureDisplay(XposedRuntime.loader())
        if (bitmap == null) {
            Log.w(TAG, "[AnyDoor] capture failed: null bitmap")
            return
        }
        val file = runCatching { persist(context, bitmap) }.getOrNull()
        bitmap.recycle()
        if (file == null) {
            Log.w(TAG, "[AnyDoor] capture persist failed")
            return
        }
        submitToBridge(context, token, file)
    }

    /** 落盘到 SystemUI 私有缓存，单文件覆盖，避免多次唤起累积临时文件 */
    private fun persist(context: Context, bitmap: Bitmap): File {
        val dir = File(context.cacheDir, CAPTURE_DIR).apply { mkdirs() }
        val file = File(dir, CAPTURE_FILE)
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return file
    }

    /** 绑定桥接服务并回传 PFD；连接超时 / 失败仅记录，不影响 SystemUI */
    private fun submitToBridge(context: Context, token: String, file: File) {
        val pfd = runCatching {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }.getOrNull() ?: return
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(file.absolutePath, bounds)

        val latch = CountDownLatch(1)
        lateinit var connection: ServiceConnection
        connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                runCatching {
                    IAnyDoorBridge.Stub.asInterface(binder)
                        ?.submitScreenshot(token, bounds.outWidth, bounds.outHeight, pfd)
                }.onFailure { Log.w(TAG, "[AnyDoor] submitScreenshot failed", it) }
                latch.countDown()
                runCatching { context.unbindService(connection) }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                latch.countDown()
            }

            override fun onNullBinding(name: ComponentName?) {
                latch.countDown()
            }
        }
        runCatching {
            context.bindService(
                Intent().setClassName(BRIDGE_PACKAGE, BRIDGE_CLASS), connection, Context.BIND_AUTO_CREATE
            )
        }.onFailure {
            Log.w(TAG, "[AnyDoor] bind bridge failed", it)
            latch.countDown()
        }
        if (!latch.await(BIND_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            Log.w(TAG, "[AnyDoor] submit bridge timeout")
        }
        runCatching { pfd.close() }
    }

    private fun tokenValid(token: String): Boolean {
        val expected = runCatching {
            XposedRuntime.prefString(
                AnyDoorSettings.PREFS_MAIN, AnyDoorSettings.KEY_BRIDGE_TOKEN, ""
            )
        }.getOrDefault("")
        return expected.isNotEmpty() && expected == token
    }

    /** 通过 ActivityThread 取当前进程 Application，避免依赖注入入口时序 */
    private fun currentApplication(): Context? = runCatching {
        Class.forName("android.app.ActivityThread")
            .getMethod("currentApplication")
            .invoke(null) as? Context
    }.getOrNull()
}