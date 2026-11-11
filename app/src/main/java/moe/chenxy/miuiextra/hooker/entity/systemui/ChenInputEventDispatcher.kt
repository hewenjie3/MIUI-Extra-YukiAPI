package moe.chenxy.miuiextra.hooker.entity.systemui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Handler
import android.os.Looper
import android.os.Parcel
import android.util.Log
import android.view.Choreographer
import android.view.InputEvent
import android.view.MotionEvent
import moe.chenxy.miuiextra.xposed.Reflect
import moe.chenxy.miuiextra.utils.ChenUtils
import java.lang.reflect.Proxy

/**
 * 手势条输入事件分发器。
 *
 * HyperOS4(Android17) 兼容性修复 —— 本方法会在 SystemUI 启动时由
 *  NavigationBarInflaterView 的构造函数 Hook 触发，一旦抛异常将导致 SystemUI 启动崩溃循环
 *  （表现为间歇性熄屏回到锁屏）。因此：
 *  1) 整个初始化过程必须完全容错，任何异常都只记录、不外抛；
 *  2) InputChannelCompat$InputEventReceiver 在 HyperOS4 已变为接口，
 *     需改用具象匿名实现类 InputChannelCompat$InputEventReceiver$1（构造参数
 *     (InputChannel, Looper, Choreographer, InputEventListener)）来创建接收器。
 *
 * MODIFIED: 新增 relay 中继通道 —— 应用内上滑手势会被 system_server 的
 *  SystemGesturesPointerEventListener pilfer 抢占，monitorGestureInput 通道在 DOWN 后
 *  立刻收到 ACTION_CANCEL 且不再有后续 MOVE。本分发器额外发布一个 relay Binder 服务端，
 *  由 system_server 侧 SystemGestureRelayHooker 调用转发完整事件流：
 *  1) init 成功后发送注册广播，把 relay binder 递交给 system_server；
 *  2) 收到 system_server 的 CODE_CONFIRM 回执后 relay 链路标记为已确认；
 *  3) relay 事件与 monitor 事件按 (eventTime, action) 去重后统一分发，
 *     保证 pilfer 场景下事件流无缝衔接、桌面场景不重复分发。
 */
object ChenInputEventDispatcher {
    /** 当前 SystemUI 进程的 Application；初始化前不可用 */
    private val appContext: Application?
        get() = runCatching {
            val activityThread = Class.forName("android.app.ActivityThread")
            activityThread.getMethod("currentApplication").invoke(null) as? Application
        }.getOrNull()

    private val listeners = ArrayList<ChenInputEventListener>()
    private val isAboveU = ChenUtils.isAboveAndroidVersion(ChenUtils.Companion.AndroidVersion.U)
    private var inited = false
    private var mInputEventReceiver: Any? = null
    private var mInputMonitor: Any? = null

    /** relay 通道：system_server 端回执确认后置 true，表示链路可用 */
    @Volatile
    private var relayConfirmed = false

    /** 主线程 Handler：relay binder 线程收到的事件先切到主线程再分发 */
    private val mainHandler = Handler(Looper.getMainLooper())

    /** 最近分发事件的去重键（eventTime * 8 + actionMasked），双通道重叠窗口去重 */
    private val recentKeys = ArrayDeque<Long>(32)

    private const val TAG = "Art_Chen"
    private const val COMPAT_PKG = "com.android.systemui.shared.system.InputChannelCompat"

    /** 与 system_server 侧 SystemGestureRelayHooker 约定的广播 action 与 transact code */
    private const val ACTION_RELAY_REGISTER = "chen.action.gesture.relay.register"

    private const val CODE_RELAY_EVENT = 1
    private const val CODE_CONFIRM = 2

    fun isInited(): Boolean {
        return inited
    }

    /** relay 链路是否已被 system_server 端确认（收到回执） */
    fun isRelayConfirmed(): Boolean {
        return relayConfirmed
    }

    fun init(context: Context, appClassLoader: ClassLoader) {
        if (inited) return
        try {
            if (isAboveU) {
                val inputEventListenerCls =
                    Reflect.loadClass("$COMPAT_PKG\$InputEventListener", appClassLoader)
                val inputManagerGlobalCls =
                    Reflect.loadClass("android.hardware.input.InputManagerGlobal", appClassLoader)
                val inputManager = Reflect.callStaticMethod(inputManagerGlobalCls, "getInstance")
                mInputMonitor = Reflect.callMethod(
                    inputManager,
                    "monitorGestureInput",
                    "Chen-HomeHandle-Touch",
                    appContext?.display?.displayId
                )
                val inputChannel = Reflect.callMethod(mInputMonitor, "getInputChannel")
                val looper: Looper? = appContext?.mainLooper
                val choreographer = Choreographer.getInstance()
                val chenListener = Proxy.newProxyInstance(
                    appClassLoader,
                    arrayOf(inputEventListenerCls)
                ) { _, _, args ->
                    val ev = args?.get(0) as InputEvent
                    dispatchDedup(ev, false)
                }

                mInputEventReceiver = createInputEventReceiver(
                    appClassLoader, inputChannel, looper, choreographer, chenListener
                )
                if (mInputEventReceiver == null) {
                    Log.w(TAG, "[ChenInputEventDispatcher] no usable InputEventReceiver, skip input feature")
                    return
                }
                inited = true
                publishRelayBinder()
                return
            }

            // Android T uses fod touch listener
            val miuiGestureListenerClass =
                Reflect.loadClass("com.android.keyguard.fod.MiuiGestureListener")
            val miuiGestureMonitorClass =
                Reflect.loadClass("com.android.keyguard.fod.MiuiGestureMonitor")
            val chenListener = Proxy.newProxyInstance(
                appClassLoader,
                arrayOf(miuiGestureListenerClass)
            ) { _, _, args ->
                notifyListeners(args?.get(0) as InputEvent, false)
            }
            val miuiGestureMonitorInstance = Reflect.callStaticMethod(
                miuiGestureMonitorClass,
                "getInstance",
                context
            )
            Reflect.callMethod(
                miuiGestureMonitorInstance,
                "registerPointerEventListener",
                chenListener
            )
            inited = true
        } catch (t: Throwable) {
            // 关键：绝不允许异常抛回 SystemUI 的 Hook，否则会导致 SystemUI 启动崩溃
            Log.e(TAG, "[ChenInputEventDispatcher] init failed, input feature disabled: $t")
        }
    }

    /**
     * 反射创建 InputEventReceiver。
     *
     * HyperOS4 上 [COMPAT_PKG]$InputEventReceiver 为接口，具体实现为其匿名子类 `$1`；
     * 旧版本则为具象类。这里按候选类名与构造签名逐一尝试，全部失败返回 null。
     *
     * @return 创建成功返回接收器实例，否则 null
     */
    private fun createInputEventReceiver(
        loader: ClassLoader,
        inputChannel: Any?,
        looper: Looper?,
        choreographer: Choreographer,
        listener: Any,
    ): Any? {
        val candidates = listOf(
            "$COMPAT_PKG\$InputEventReceiver\$1",
            "$COMPAT_PKG\$InputEventReceiver",
        )
        for (name in candidates) {
            val cls = runCatching { Reflect.loadClass(name, loader) }.getOrNull() ?: continue
            // 优先匹配 (InputChannel, Looper, Choreographer, InputEventListener)
            val ctor = cls.declaredConstructors.firstOrNull {
                it.parameterTypes.size == 4 && it.parameterTypes[0].name == "android.view.InputChannel"
            } ?: cls.declaredConstructors.firstOrNull { it.parameterTypes.size == 4 }
            if (ctor != null) {
                runCatching { ctor.isAccessible = true }
                runCatching {
                    return ctor.newInstance(inputChannel, looper, choreographer, listener)
                }.onSuccess { return it }
            }
            // 兼容旧版 5 参 (name, InputChannel, Looper, Choreographer, InputEventListener)
            val ctor5 = cls.declaredConstructors.firstOrNull { it.parameterTypes.size == 5 }
            if (ctor5 != null) {
                runCatching { ctor5.isAccessible = true }
                runCatching {
                    return ctor5.newInstance(
                        "ChenHomeHandleTouchHandler", inputChannel, looper, choreographer, listener
                    )
                }.onSuccess { return it }
            }
        }
        return null
    }

    fun unregister() {
        mInputEventReceiver?.let { receiver ->
            runCatching { Reflect.callMethod(receiver, "dispose") }
        }
        mInputMonitor?.let { monitor ->
            runCatching { Reflect.callMethod(monitor, "dispose") }
        }
        relayConfirmed = false
        inited = false
    }

    /**
     * 发布 relay Binder 服务端并广播给 system_server。
     *
     * MODIFIED: 监听 system_server 侧 SystemGestureRelayHooker 转发的 MotionEvent。
     * code=1 为事件转发（oneway，切主线程后去重分发）；
     * code=2 为链路确认回执。
     */
    private fun publishRelayBinder() {
        try {
            val relayBinder = object : Binder() {
                override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                    if (code == CODE_CONFIRM) {
                        if (!relayConfirmed) {
                            relayConfirmed = true
                        }
                        return true
                    }
                    if (code == CODE_RELAY_EVENT) {
                        val ev = runCatching {
                            @Suppress("DEPRECATION")
                            data.readParcelable<MotionEvent>(MotionEvent::class.java.classLoader)
                        }.getOrNull() ?: return true
                        mainHandler.post {
                            dispatchDedup(ev, true)
                            ev.recycle()
                        }
                        return true
                    }
                    return super.onTransact(code, data, reply, flags)
                }
            }
            val intent = Intent(ACTION_RELAY_REGISTER)
            val extras = android.os.Bundle()
            extras.putBinder("relay", relayBinder)
            intent.putExtras(extras)
            appContext?.sendBroadcast(intent)
        } catch (t: Throwable) {
            Log.e(TAG, "[ChenInputEventDispatcher] publish relay binder failed: $t")
        }
    }

    /**
     * 双通道事件去重分发。
     *
     * monitor 通道与 relay 通道在 pilfer 前的重叠窗口会收到同一物理事件
     * （eventTime 与 action 完全一致），按 (eventTime, actionMasked) 去重；
     * pilfer 后 monitor 通道被 CANCEL 终结，relay 通道无缝接管后续事件。
     */
    private fun dispatchDedup(inputEvent: InputEvent, fromRelay: Boolean) {
        if (inputEvent is MotionEvent) {
            val key = inputEvent.eventTime * 8 + inputEvent.actionMasked
            synchronized(recentKeys) {
                if (recentKeys.contains(key)) return
                recentKeys.addLast(key)
                while (recentKeys.size > 32) {
                    recentKeys.removeFirst()
                }
            }
        }
        notifyListeners(inputEvent, fromRelay)
    }

    private fun notifyListeners(inputEvent: InputEvent, fromRelay: Boolean) {
        try {
            for (listener in listeners) {
                listener.onInputEvent(inputEvent, fromRelay)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "[ChenInputEventDispatcher] notify failed: $t")
        }
    }

    fun registerInputEventListener(chenInputEventListener: ChenInputEventListener) {
        listeners.add(chenInputEventListener)
    }

    fun unregisterInputEventListener(chenInputEventListener: ChenInputEventListener) {
        listeners.remove(chenInputEventListener)
    }
}

interface ChenInputEventListener {
    /**
     * @param inputEvent 触摸事件
     * @param fromRelay true 表示来自 system_server relay 通道（pilfer 后的真实事件流），
     *                   false 表示来自 SystemUI monitor 通道
     */
    fun onInputEvent(inputEvent: InputEvent, fromRelay: Boolean)
}
