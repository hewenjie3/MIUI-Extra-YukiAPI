package moe.chenxy.miuiextra.hooker.entity.systemui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Binder
import android.os.Handler
import android.os.Looper
import android.os.Parcel
import android.util.Log
import android.view.Choreographer
import android.view.InputEvent
import android.view.MotionEvent
import de.robv.android.xposed.XposedHelpers
import moe.chenxy.miuiextra.hooker.entity.systemui.HomeHandleAnimatorHooker.appContext
import moe.chenxy.miuiextra.hooker.entity.systemui.HomeHandleAnimatorHooker.toClass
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

    /** 与 launcher 侧 HomeGestureRelayHooker 约定的「重新发布」请求广播 action */
    private const val ACTION_RELAY_REQUEST = "chen.action.gesture.relay.request"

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
                val inputEventListenerCls = "$COMPAT_PKG\$InputEventListener".toClass(appClassLoader)
                val inputManagerGlobalCls = "android.hardware.input.InputManagerGlobal".toClass(appClassLoader)
                val inputManager = XposedHelpers.callStaticMethod(inputManagerGlobalCls, "getInstance")
                mInputMonitor = XposedHelpers.callMethod(
                    inputManager,
                    "monitorGestureInput",
                    "Chen-HomeHandle-Touch",
                    appContext?.display?.displayId
                )
                val inputChannel = XposedHelpers.callMethod(mInputMonitor, "getInputChannel")
                val looper: Looper? = appContext?.mainLooper
                val choreographer = Choreographer.getInstance()
                val chenListener = Proxy.newProxyInstance(
                    appClassLoader,
                    arrayOf(inputEventListenerCls)
                ) { _, _, args ->
                    val ev = args?.get(0) as InputEvent
                    dispatchDedup(ev)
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
                registerRelayRequestReceiver()
                return
            }

            // Android T uses fod touch listener
            val miuiGestureListenerClass = "com.android.keyguard.fod.MiuiGestureListener".toClass()
            val miuiGestureMonitorClass = "com.android.keyguard.fod.MiuiGestureMonitor".toClass()
            val chenListener = Proxy.newProxyInstance(
                appClassLoader,
                arrayOf(miuiGestureListenerClass)
            ) { _, _, args ->
                notifyListeners(args?.get(0) as InputEvent)
            }
            val miuiGestureMonitorInstance = XposedHelpers.callStaticMethod(
                miuiGestureMonitorClass,
                "getInstance",
                context
            )
            XposedHelpers.callMethod(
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
            val cls = runCatching { name.toClass(loader) }.getOrNull() ?: continue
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
        runCatching {
            XposedHelpers.callMethod(mInputEventReceiver, "dispose")
        }
        runCatching {
            XposedHelpers.callMethod(mInputMonitor, "dispose")
        }
        relayConfirmed = false
        inited = false
    }

    /**
     * 注册 launcher 端「重新发布」请求广播。
     *  launcher（HomeGestureRelayHooker）启动可能晚于本类 init，首次发布的
     *  relay binder 广播 launcher 收不到；收到请求后重新 publish 一次，
     *  使 launcher 与 system_server 双方都能拿到最新 binder。
     */
    private fun registerRelayRequestReceiver() {
        runCatching {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    if (intent?.action != ACTION_RELAY_REQUEST) return
                    val callingUid = Binder.getCallingUid()
                    val pkgs = ctx?.packageManager?.getPackagesForUid(callingUid)
                    if (pkgs?.contains("com.miui.home") != true) {
                        Log.w(TAG, "[ChenInputEventDispatcher] relay request denied for uid $callingUid")
                        return
                    }
                    publishRelayBinder()
                }
            }
            appContext?.registerReceiver(
                receiver, IntentFilter(ACTION_RELAY_REQUEST), Context.RECEIVER_EXPORTED
            )
        }.onFailure {
            Log.e(TAG, "[ChenInputEventDispatcher] register request receiver failed: $it")
        }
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
                            dispatchDedup(ev)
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
    private fun dispatchDedup(inputEvent: InputEvent) {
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
        notifyListeners(inputEvent)
    }

    private fun notifyListeners(inputEvent: InputEvent) {
        try {
            for (listener in listeners) {
                listener.onInputEvent(inputEvent)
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
    fun onInputEvent(inputEvent: InputEvent)
}
