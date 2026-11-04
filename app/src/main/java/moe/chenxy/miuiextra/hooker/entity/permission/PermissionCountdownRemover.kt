package moe.chenxy.miuiextra.hooker.entity.permission

import android.os.CountDownTimer
import android.os.Handler
import android.util.Log
import com.highcapable.yukihookapi.hook.entity.YukiBaseHooker
import com.highcapable.yukihookapi.hook.factory.method
import com.highcapable.yukihookapi.hook.factory.toClassOrNull
import de.robv.android.xposed.XSharedPreferences
import moe.chenxy.miuiextra.BuildConfig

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
object PermissionCountdownRemover : YukiBaseHooker() {

    private const val TAG = "ChenPermCd"

    private const val INTERCEPT_FRAGMENT = "com.miui.permcenter.privacymanager.InterceptBaseFragment"

    /** 设置页开关：是否去除权限确认弹窗的读秒，默认开启。 */
    private const val PREF_SKIP_COUNTDOWN = "chen_permission_countdown_skip"

    private val KEYWORDS = arrayOf(
        "permcenter", "permission", "privacy", "revoc", "accessib", "notificationaccess"
    )

    override fun onHook() {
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
            INTERCEPT_FRAGMENT.toClassOrNull()?.method {
                name = "f0"
                paramCount = 0
            }?.hook {
                after {
                    val fragment = this.instance ?: return@after
                    if (!isEnabled()) return@after
                    runCatching {
                        (findField(fragment, "b") as? Handler)?.removeCallbacksAndMessages(null)
                    }.onFailure { Log.w(TAG, "cancel intercept countdown failed", it) }
                    this.result = 0
                    Log.w(TAG, "intercept countdown skipped: ${fragment.javaClass.name}")
                }
            }
            Log.w(TAG, "hooked InterceptBaseFragment.f0")
        }.onFailure { Log.w(TAG, "hook InterceptBaseFragment.f0 failed: $it") }
    }

    /**
     * 通用 CountDownTimer 读秒（部分权限确认弹窗仍在使用）。
     */
    private fun hookCountDownTimer() {
        runCatching {
            "android.os.CountDownTimer".toClassOrNull()?.method {
                name = "start"
                paramCount = 0
            }?.hook {
                before {
                    if (!isEnabled()) return@before
                    val instance = this.instance ?: return@before
                    val className = instance.javaClass.name
                    val lower = className.lowercase()
                    if (KEYWORDS.none { lower.contains(it) }) return@before
                    runCatching {
                        CountDownTimer::class.java
                            .getDeclaredField("mMillisInFuture")
                            .apply { isAccessible = true }
                            .setLong(instance, 0L)
                        Log.w(TAG, "countdown skipped: $className")
                    }.onFailure { Log.w(TAG, "skip countdown failed: $className", it) }
                }
            }
            Log.w(TAG, "hooked CountDownTimer.start")
        }.onFailure { Log.w(TAG, "hook CountDownTimer.start failed: $it") }
    }

    /**
     * 读取设置页开关，默认开启。
     *
     * 每次都新建 [XSharedPreferences] 实例重新解析文件：部分 LSPosed 实现下
     * 常驻进程里 `reload()` 不会刷新缓存，会导致开关改了却不生效。
     */
    private fun isEnabled(): Boolean {
        return runCatching {
            XSharedPreferences(BuildConfig.APPLICATION_ID, "chen_main_settings")
                .getBoolean(PREF_SKIP_COUNTDOWN, true)
        }.getOrDefault(true)
    }

    /**
     * 沿类继承链查找字段，兼容 Fragment 子类访问基类私有字段。
     */
    private fun findField(instance: Any, name: String): Any? {
        var clazz: Class<*>? = instance.javaClass
        while (clazz != null && clazz != Any::class.java) {
            try {
                return clazz.getDeclaredField(name).apply { isAccessible = true }.get(instance)
            } catch (_: NoSuchFieldException) {
                clazz = clazz.superclass
            }
        }
        return null
    }
}
