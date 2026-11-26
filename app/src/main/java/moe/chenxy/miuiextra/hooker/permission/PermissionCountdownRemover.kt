package moe.chenxy.miuiextra.hooker.permission

import android.annotation.SuppressLint
import android.os.CountDownTimer
import android.os.Handler
import android.os.Process
import android.util.Log
import moe.chenxy.miuiextra.xposed.Reflect
import moe.chenxy.miuiextra.xposed.XposedRuntime
import moe.chenxy.miuiextra.xposed.intercept

/**
 * 去除权限确认类弹窗的"读秒"等待。
 *
 * 目前覆盖两条路径：
 * 1. HyperOS 危险权限拦截弹窗（无障碍 / 通知使用权 / 隐私授权等）：
 *    弹窗由 [INTERCEPT_FRAGMENT] 承载，它的 `f0()` 会创建一个每秒递减的
 *    私有 Handler 并返回剩余秒数，`k0(int)` 负责刷新「确定（N）」文案。
 *    这里把 `f0()` 的返回值改成 0，并取消仍在排队的 Handler 消息，
 *    使弹窗直接进入"倒计时结束"分支，按钮立即变为「确定」。
 * 2. 其它仍使用 [CountDownTimer] 的权限确认弹窗：把总时长改为 0。
 *
 * 仅对权限相关倒计时生效，避免误伤锁屏重试、SOS、分辨率切换等倒计时。
 */
object PermissionCountdownRemover {

    private const val TAG = "ChenPermCd"

    private const val INTERCEPT_FRAGMENT = "com.miui.permcenter.privacymanager.InterceptBaseFragment"

    /** 设置页开关：是否去除权限确认弹窗的读秒，默认开启。 */
    private const val PREF_SKIP_COUNTDOWN = "chen_permission_countdown_skip"

    private val KEYWORDS = arrayOf(
        "permcenter", "permission", "privacy", "revoc", "accessib", "notificationaccess"
    )

    fun onHook() {
        hookInterceptFragment()
        hookCountDownTimer()
    }

    /**
     * 危险权限拦截弹窗：让倒计时立即归零。
     *
     * `f0()` 内部已经创建并启动了倒计时 Handler，因此除了把返回值改成 0
     * 让 initData() 走"已结束"分支外，还必须取消排队中的消息，
     * 否则 Handler 仍会每秒回调 k0() 把文案改回「确定（N）」。
     */
    private fun hookInterceptFragment() {
        runCatching {
            val fragmentClass = Reflect.loadClassOrNull(INTERCEPT_FRAGMENT)
            if (fragmentClass == null) {
                // 该弹窗类只存在于部分进程（如 permcenter），取不到时必须留痕，否则无从排查读秒未去掉
                Log.w(TAG, "skip InterceptBaseFragment: class not found (pid=${Process.myPid()})")
                return
            }
            val f0 = Reflect.findMethod(fragmentClass, "f0", paramCount = 0)
            f0.intercept { chain ->
                val result = chain.proceed()
                val fragment = chain.thisObject ?: return@intercept result
                if (!isEnabled()) return@intercept result
                runCatching {
                    (Reflect.getObjectField(fragment, "b") as? Handler)
                        ?.removeCallbacksAndMessages(null)
                }.onFailure { Log.w(TAG, "cancel intercept countdown failed", it) }
                Log.w(TAG, "intercept countdown skipped: ${fragment.javaClass.name}")
                0
            }
            Log.w(TAG, "hooked InterceptBaseFragment.f0")
        }.onFailure { Log.w(TAG, "hook InterceptBaseFragment.f0 failed: $it") }
    }

    /**
     * 通用 CountDownTimer 读秒（部分权限确认弹窗仍在使用）。
     */
    @SuppressLint("SoonBlockedPrivateApi") // targetSdk 35 起该字段会被隐藏 API 拦截，失败由 runCatching 降级
    private fun hookCountDownTimer() {
        runCatching {
            val timerClass = Reflect.loadClassOrNull("android.os.CountDownTimer") ?: return
            val start = Reflect.findMethod(timerClass, "start", paramCount = 0)
            start.intercept { chain ->
                val instance = chain.thisObject
                if (instance != null && isEnabled()) {
                    val className = instance.javaClass.name
                    val lower = className.lowercase()
                    if (KEYWORDS.any { lower.contains(it) }) {
                        runCatching {
                            CountDownTimer::class.java
                                .getDeclaredField("mMillisInFuture")
                                .apply { isAccessible = true }
                                .setLong(instance, 0L)
                            Log.w(TAG, "countdown skipped: $className")
                        }.onFailure { Log.w(TAG, "skip countdown failed: $className", it) }
                    }
                }
                chain.proceed()
            }
            Log.w(TAG, "hooked CountDownTimer.start")
        }.onFailure { Log.w(TAG, "hook CountDownTimer.start failed: $it") }
    }

    /**
     * 读取设置页开关，默认开启。
     *
     * 远程 prefs 由框架异步镜像，存在到达延迟；该开关仅在拦截计时器启动时取值一次，
     * 不承担"改完立即生效"的职责。
     */
    private fun isEnabled(): Boolean = runCatching {
        XposedRuntime.prefBoolean("chen_main_settings", PREF_SKIP_COUNTDOWN, true)
    }.getOrDefault(true)
}
