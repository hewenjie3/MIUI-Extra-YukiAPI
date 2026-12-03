package moe.chenxy.miuiextra.hooker.media

import android.app.Activity
import android.util.Log
import moe.chenxy.miuiextra.hooker.anydoor.AnyDoorBridgeClient
import moe.chenxy.miuiextra.xposed.intercept

/**
 * 采集生命周期触发点。
 *
 * 1. `Activity#onPause`：目标应用失焦瞬间，在主线程把可见 ImageView 重绘成字节缓存，
 *    随后把候选推送到模块 App 并解绑（MIUI 只允许一个客户端绑定该服务）。
 * 2. `Activity#onResume`：回到前台时重新建立绑定，为下一次失焦推送做准备。
 *
 * MIUI 会把退到后台的应用主线程冻结，冻结后 `view.draw` 不再执行，
 * 所以重绘必须发生在 onPause 这一刻。
 *
 * hook 基类 [Activity] 覆盖全部子类；回调 `runCatching`，任何异常都不影响宿主。
 *
 * @author Art_Chen
 * @since 2026-12-03
 */
object AnyDoorLifecycleHooker {

    private const val TAG = "Art_Chen"

    private var installed = false

    fun onHook() {
        if (installed) return
        installed = true
        runCatching {
            Activity::class.java.getDeclaredMethod("onPause").intercept { chain ->
                val result = chain.proceed()
                runCatching {
                    AnyDoorMediaRepo.captureVisibleViews()
                    AnyDoorBridgeClient.pushAndRelease()
                }
                result
            }
            Activity::class.java.getDeclaredMethod("onResume").intercept { chain ->
                val result = chain.proceed()
                runCatching { AnyDoorBridgeClient.ensureBound() }
                result
            }
            Log.i(TAG, "[AnyDoor] lifecycle hooker installed")
        }.onFailure { Log.w(TAG, "[AnyDoor] hook Activity lifecycle failed", it) }
    }
}