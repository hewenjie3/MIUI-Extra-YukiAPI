package moe.chenxy.miuiextra.hooker.framework

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import moe.chenxy.miuiextra.data.prefs.PrefsLiveSync
import moe.chenxy.miuiextra.xposed.Reflect
import moe.chenxy.miuiextra.xposed.XposedRuntime
import moe.chenxy.miuiextra.xposed.intercept
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

/**
 * system_server 侧「逐应用沉浸」Hooker。
 *
 * 应用窗口的布局 frame 与应用进程收到的 insets 都来自
 * `WindowState#getInsetsState(boolean)`（DisplayPolicy#layoutWindowLw 与
 * WindowState#fillInsetsState 均调用它），因此对该窗口的 `navigationBars` 源裁空
 * 即可让窗口延伸到屏幕底部；全局导航栏 inset 保持系统原值不动，切换应用不再有任何
 * 全局重排，从根源消除占位抖动。
 *
 * 规则（沉浸开关开启时）：桌面与白名单保留系统占位，其余 activity 窗口沉浸为 0。
 * 配置启动时读取远程 prefs 一次，之后由 [PrefsLiveSync] 广播实时刷新（远程 prefs
 * 在注入进程内有缓存，仅轮询读取无法感知设置页的实时修改）。
 *
 * @author Art_Chen
 * @since 2026-11-12
 */
object ImmersiveWindowHooker {

    private const val TAG = "Art_Chen"
    private const val PREFS_GROUP = "chen_main_settings"
    private const val KEY_NO_SPACE = "chen_home_handle_no_space"
    private const val KEY_LIFT_APPS = "chen_home_handle_lift_apps"
    private const val DEFAULT_LIFT_APPS = "com.tencent.mm,com.ss.android.ugc.aweme"
    private const val HOME_PACKAGE = "com.miui.home"

    @Volatile
    private var immersiveEnabled = false

    @Volatile
    private var keepPackages: Set<String> = emptySet()

    @Volatile
    private var configLoaded = false

    /** 首次配置读取失败时的重试时间点，避免在布局热路径上反复读取 */
    @Volatile
    private var nextConfigRetryAt = 0L

    private val receiverInstalled = AtomicBoolean(false)

    /** 配置加载与广播注册只在主线程执行，避免在 WMS 持有 WindowManagerGlobalLock 的路径上做 binder 调用 */
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    /** 配置加载与广播注册是否已投递，CAS 保证多线程 getInsetsState 下只投递一次 */
    private val configTaskPosted = AtomicBoolean(false)

    /** 广播注册失败后的重试时间点，避免布局热路径上反复投递任务 */
    @Volatile
    private var nextReceiverAttemptAt = 0L

    fun onHook() {
        runCatching { install() }
            .onFailure { Log.w(TAG, "[Immersive] install failed", it) }
    }

    private fun install() {
        val windowStateCls = Reflect.loadClassOrNull("com.android.server.wm.WindowState")
            ?: return logMissing("WindowState")
        val insetsStateCls = Reflect.loadClassOrNull("android.view.InsetsState")
            ?: return logMissing("InsetsState")
        val insetsSourceCls = Reflect.loadClassOrNull("android.view.InsetsSource")
            ?: return logMissing("InsetsSource")
        val typeCls = Reflect.loadClassOrNull("android.view.WindowInsets\$Type")
            ?: return logMissing("WindowInsets.Type")

        val navBarsType =
            Reflect.findMethod(typeCls, "navigationBars", paramCount = 0).invoke(null) as Int
        val activityRecordField: Field = Reflect.findField(windowStateCls, "mActivityRecord")
        val contextField: Field = Reflect.findField(windowStateCls, "mContext")
        val getOwningPackage: Method =
            Reflect.findMethod(windowStateCls, "getOwningPackage", paramCount = 0)
        val copyCtor: Constructor<*> = Reflect.findConstructor(
            insetsStateCls, insetsStateCls, Boolean::class.javaPrimitiveType!!
        )
        val sourceSize: Method = Reflect.findMethod(insetsStateCls, "sourceSize", paramCount = 0)
        val sourceAt: Method = Reflect.findMethod(
            insetsStateCls, "sourceAt", parameterTypes = arrayOf(Int::class.javaPrimitiveType!!)
        )
        val getType: Method = Reflect.findMethod(insetsSourceCls, "getType", paramCount = 0)
        val getFrame: Method = Reflect.findMethod(insetsSourceCls, "getFrame", paramCount = 0)
        val setFrame: Method = Reflect.findMethod(
            insetsSourceCls, "setFrame", parameterTypes = arrayOf(Rect::class.java)
        )
        val emptyRect = Rect()

        /** 导航栏源是否仍占位；已为空（如应用本就沉浸）时无需复制 InsetsState */
        fun hasNavigationBarPlaceholder(state: Any): Boolean {
            var i = sourceSize.invoke(state) as Int
            while (i-- > 0) {
                val source = sourceAt.invoke(state, i) ?: continue
                if (getType.invoke(source) as Int == navBarsType) {
                    val frame = getFrame.invoke(source) as? Rect ?: continue
                    if (!frame.isEmpty) return true
                }
            }
            return false
        }

        val getInsetsState: Method = Reflect.findMethod(
            windowStateCls,
            "getInsetsState",
            parameterTypes = arrayOf(Boolean::class.javaPrimitiveType!!)
        )

        getInsetsState.intercept { chain ->
            val win = chain.thisObject
            if (win != null) ensureConfig(win, contextField)
            val state = chain.proceed() ?: return@intercept null
            if (!immersiveEnabled || win == null) return@intercept state
            // 仅处理 activity 窗口，导航栏 / 状态栏等系统窗口保持原值
            if (activityRecordField.get(win) == null) return@intercept state
            val pkg = getOwningPackage.invoke(win) as? String ?: return@intercept state
            if (pkg == HOME_PACKAGE || pkg == "android" || pkg == "com.android.systemui" ||
                keepPackages.contains(pkg)
            ) {
                return@intercept state
            }
            // 导航栏源已不占位时直接复用原 state，避免一次无意义的 InsetsState 深拷贝
            if (!hasNavigationBarPlaceholder(state)) return@intercept state

            val copy = copyCtor.newInstance(state, true)
            var i = sourceSize.invoke(copy) as Int
            while (i-- > 0) {
                val source = sourceAt.invoke(copy, i) ?: continue
                if (getType.invoke(source) as Int == navBarsType) {
                    // 源 frame 置空等价于该源不占位，应用窗口即可延伸到屏幕底部
                    setFrame.invoke(source, emptyRect)
                }
            }
            copy
        }
        Log.i(TAG, "[Immersive] WindowState#getInsetsState hooked")
    }

    /**
     * 首次调用时异步加载配置并注册配置变更广播；之后仅依赖广播刷新。
     *
     * 注意：本方法运行在 `WindowState#getInsetsState` 内，调用链持有
     * `WindowManagerGlobalLock`。若在此同步 `registerReceiver` 或读取远程 prefs，
     * 会与 AMS 的 `preBindApplication` 形成锁反转，开机阶段直接死锁并被 Watchdog
     * 杀掉 system_server（表现为开机极慢/反复重启）。因此所有跨进程操作必须
     * post 到主线程、在锁外执行。
     */
    private fun ensureConfig(win: Any, contextField: Field) {
        if (receiverInstalled.get()) return
        val now = SystemClock.uptimeMillis()
        if (now < nextReceiverAttemptAt) return
        val ctx = runCatching { contextField.get(win) as? Context }.getOrNull() ?: return
        if (!configTaskPosted.compareAndSet(false, true)) return
        nextReceiverAttemptAt = now + 1000L
        mainHandler.post {
            try {
                if (configLoaded || loadInitialConfig()) {
                    runCatching { installReceiver(ctx) }
                        .onSuccess { receiverInstalled.set(true) }
                        .onFailure { Log.w(TAG, "[Immersive] register prefs receiver failed", it) }
                }
            } finally {
                configTaskPosted.set(false)
            }
        }
    }

    private fun loadInitialConfig(): Boolean {
        val now = SystemClock.uptimeMillis()
        if (now < nextConfigRetryAt) return false
        nextConfigRetryAt = now + 1000L
        return runCatching {
            immersiveEnabled = XposedRuntime.prefBoolean(PREFS_GROUP, KEY_NO_SPACE, false)
            keepPackages = parseKeepPackages(
                XposedRuntime.prefString(PREFS_GROUP, KEY_LIFT_APPS, DEFAULT_LIFT_APPS)
            )
            configLoaded = true
            true
        }.getOrDefault(false)
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag") // API 33 以下分支无 flag 要求
    private fun installReceiver(ctx: Context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.getStringExtra(PrefsLiveSync.EXTRA_PREFS_NAME) != PREFS_GROUP) return
                @Suppress("UNCHECKED_CAST")
                val map = intent.getSerializableExtra(PrefsLiveSync.EXTRA_PREFS_MAP)
                    as? Map<String, String> ?: return
                immersiveEnabled =
                    PrefsLiveSync.decodeBoolean(map[KEY_NO_SPACE], immersiveEnabled)
                map[KEY_LIFT_APPS]?.let { raw ->
                    if (raw.startsWith("s:")) {
                        keepPackages = parseKeepPackages(raw.substring(2))
                    }
                }
                configLoaded = true
            }
        }
        val filter = IntentFilter(PrefsLiveSync.ACTION_PREFS_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ctx.registerReceiver(
                receiver, filter, PrefsLiveSync.PREFS_SYNC_PERMISSION, null,
                Context.RECEIVER_EXPORTED
            )
        } else {
            ctx.registerReceiver(receiver, filter, PrefsLiveSync.PREFS_SYNC_PERMISSION, null)
        }
    }

    private fun parseKeepPackages(raw: String): Set<String> =
        raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    private fun logMissing(name: String) {
        Log.w(TAG, "[Immersive] $name not found, per-app immersive disabled")
    }
}
