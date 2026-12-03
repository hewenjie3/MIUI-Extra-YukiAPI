package moe.chenxy.miuiextra.hooker.media

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import moe.chenxy.miuiextra.data.prefs.AnyDoorSettings
import moe.chenxy.miuiextra.hooker.anydoor.AnyDoorBridgeClient
import moe.chenxy.miuiextra.xposed.XposedRuntime

/**
 * 目标应用进程内的采集安装器。
 *
 * 仅当总开关开启时安装解码绑定与视图反射两路 Hook，并建立到模块 App 的桥接长连接；
 * 关闭时安装即返回，目标进程内不加载任何采集逻辑。
 *
 * `onPackageReady` 阶段 `Application` 可能尚未创建，故按短间隔重试取得 Context。
 *
 * @author Art_Chen
 * @since 2026-12-02
 */
object AnyDoorCollectorInstaller {

    private const val TAG = "Art_Chen"
    private const val CONTEXT_RETRY_MS = 500L
    private const val ATTEMPT_MAX = 10

    @Volatile
    private var installed = false

    @Volatile
    private var retrying = false

    fun install() {
        if (installed || retrying) return
        // 5.13：总开关关闭时零安装、零开销
        val enabled = XposedRuntime.prefBoolean(
            AnyDoorSettings.PREFS_MAIN,
            AnyDoorSettings.KEY_ENABLED,
            AnyDoorSettings.DEFAULT_ENABLED,
        )
        if (!enabled) {
            Log.i(TAG, "[AnyDoor] collector skipped: disabled")
            return
        }
        retrying = true
        installWithRetry(ATTEMPT_MAX)
    }

    private fun installWithRetry(remainAttempts: Int) {
        val context = currentApplication()
        if (context == null) {
            if (remainAttempts <= 0) {
                retrying = false
                Log.w(TAG, "[AnyDoor] collector: no application context")
                return
            }
            Handler(Looper.getMainLooper())
                .postDelayed({ installWithRetry(remainAttempts - 1) }, CONTEXT_RETRY_MS)
            return
        }
        retrying = false
        installed = true
        runCatching {
            AnyDoorMediaRepo.attach(context)
            AnyDoorBridgeClient.attach(context, AnyDoorMediaRepo)
            AnyDoorImageHooker.onHook()
            AnyDoorDecodeHooker.onHook()
            AnyDoorLifecycleHooker.onHook()
            Log.i(TAG, "[AnyDoor] collector installed")
        }.onFailure { Log.w(TAG, "[AnyDoor] collector install failed", it) }
    }

    /** 通过 ActivityThread 取当前进程 Application，避免依赖注入入口时序 */
    private fun currentApplication(): Context? = runCatching {
        Class.forName("android.app.ActivityThread")
            .getMethod("currentApplication")
            .invoke(null) as? Context
    }.getOrNull()
}