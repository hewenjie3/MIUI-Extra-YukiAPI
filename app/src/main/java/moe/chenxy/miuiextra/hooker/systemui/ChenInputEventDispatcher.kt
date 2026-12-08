package moe.chenxy.miuiextra.hooker.systemui

import android.app.BroadcastOptions
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Parcel
import android.util.Log
import android.view.Choreographer
import android.view.InputEvent
import android.view.MotionEvent
import moe.chenxy.miuiextra.hooker.InputRelayProtocol
import moe.chenxy.miuiextra.xposed.Reflect
import moe.chenxy.miuiextra.util.ChenUtils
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
 *     保证 pilfer 场景下事件流无缝衔接、桌面场景不重复分发；
 *  4) 同一 relay binder 兼作音量键通道（code=3），向 [VolumeKeyListener] 订阅者派发音量键 DOWN/UP。
 */
object ChenInputEventDispatcher {
    /** 当前 SystemUI 进程的 Context；由 [init] 传入，避免反射 ActivityThread 隐藏 API */
    @Volatile
    private var appContext: Context? = null

    private val listeners = ArrayList<ChenInputEventListener>()
    private val isAboveU = ChenUtils.isAboveAndroidVersion(ChenUtils.Companion.AndroidVersion.U)
    private var inited = false
    private var mInputEventReceiver: Any? = null
    private var mInputMonitor: Any? = null

    /** relay 通道：system_server 端回执确认后置 true，表示链路可用 */
    @Volatile
    private var relayConfirmed = false

    /** relay Binder 强引用：本地 Binder 被回收会销毁 binder 节点，system_server 侧转发将全部失效 */
    @Volatile
    private var relayBinder: Binder? = null

    /** 主线程 Handler：relay binder 线程收到的事件先切到主线程再分发 */
    private val mainHandler = Handler(Looper.getMainLooper())

    /** 最近分发事件的去重键（eventTime * 8 + actionMasked），双通道重叠窗口去重 */
    private val recentKeys = ArrayDeque<Long>(32)

    private const val TAG = "Art_Chen"
    private const val COMPAT_PKG = "com.android.systemui.shared.system.InputChannelCompat"

    /** 与 system_server 侧 SystemGestureRelayHooker 约定的广播 action 与 transact code */
    private const val ACTION_RELAY_REGISTER = "chen.action.gesture.relay.register"

    /** 注册广播重发次数与间隔：链路确认前持续重试，覆盖接收器未就绪 / 中继中断 */
    private const val RELAY_REGISTER_ATTEMPTS = 10
    private const val RELAY_REGISTER_INTERVAL_MS = 2000L

    /** 音量键订阅者：回调在 SystemUI 主线程执行 */
    @Volatile
    private var volumeKeyListener: VolumeKeyListener? = null

    fun isInited(): Boolean {
        return inited
    }

    /** relay 链路是否已被 system_server 端确认（收到回执） */
    fun isRelayConfirmed(): Boolean {
        return relayConfirmed
    }

    fun init(context: Context, appClassLoader: ClassLoader) {
        if (inited) return
        appContext = context.applicationContext
        // 上次初始化失败可能已创建输入通道：重试前先释放，避免 InputChannel 累积
        releaseInputChannel()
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
                    context.display?.displayId
                )
                val inputChannel = Reflect.callMethod(mInputMonitor, "getInputChannel")
                val looper: Looper? = context.mainLooper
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

    /** 释放上次初始化失败留下的输入通道：重试时避免重复创建 InputChannel */
    private fun releaseInputChannel() {
        mInputEventReceiver?.let { receiver ->
            runCatching { receiver.javaClass.getMethod("dispose").invoke(receiver) }
                .onFailure { Log.w(TAG, "[ChenInputEventDispatcher] dispose stale receiver failed: $it") }
        }
        mInputEventReceiver = null
        mInputMonitor = null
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

    /**
     * 发布 relay Binder 服务端并广播给 system_server。
     *
     * MODIFIED: 监听 system_server 侧 SystemGestureRelayHooker 转发的输入事件。
     * code=1 为 MotionEvent 转发（oneway，切主线程后去重分发）；
     * code=2 为链路确认回执；code=3 为音量键（keyCode + action）。
     * transact code 见 [InputRelayProtocol]。
     */
    private fun publishRelayBinder() {
        // 单例持有：进程内只创建一个 relay Binder，避免重发注册时产生多个 binder 节点
        val binder = relayBinder ?: object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code == InputRelayProtocol.CODE_CONFIRM) {
                    relayConfirmed = true
                    return true
                }
                if (code == InputRelayProtocol.CODE_TOUCH_EVENT) {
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
                if (code == InputRelayProtocol.CODE_VOLUME_KEY) {
                    val keyCode = data.readInt()
                    val action = data.readInt()
                    mainHandler.post { volumeKeyListener?.onVolumeKey(keyCode, action) }
                    return true
                }
                return super.onTransact(code, data, reply, flags)
            }
        }.also { relayBinder = it }

        sendRelayRegister(binder)
        scheduleRelayRegisterRetry(binder, RELAY_REGISTER_ATTEMPTS - 1)
    }

    /**
     * 广播 relay Binder 给 system_server。
     *
     * API 34+ 随广播附带发送方身份（[BroadcastOptions.setShareIdentityEnabled]），
     * 接收端才能用 `BroadcastReceiver.getSentFromUid()` 校验来源为 SystemUI。
     */
    private fun sendRelayRegister(binder: Binder) {
        val context = appContext ?: return
        runCatching {
            val intent = Intent(ACTION_RELAY_REGISTER)
            intent.putExtras(android.os.Bundle().apply { putBinder("relay", binder) })
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                context.sendBroadcast(
                    intent, null,
                    BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle()
                )
            } else {
                context.sendBroadcast(intent)
            }
        }.onFailure {
            Log.e(TAG, "[ChenInputEventDispatcher] publish relay binder failed: $it")
        }
    }

    /** 链路未确认时按固定间隔重发注册广播，确认后立即停止 */
    private fun scheduleRelayRegisterRetry(binder: Binder, remain: Int) {
        if (remain <= 0) return
        mainHandler.postDelayed({
            if (relayConfirmed) return@postDelayed
            sendRelayRegister(binder)
            scheduleRelayRegisterRetry(binder, remain - 1)
        }, RELAY_REGISTER_INTERVAL_MS)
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
            val action = inputEvent.actionMasked
            // 终止事件不参与去重：重复的 UP/CANCEL 只是幂等松手，
            // 而任意一路被去重掉都会让按下态无法回落（双通道去重必须保证松手一定送达）。
            if (action != MotionEvent.ACTION_UP && action != MotionEvent.ACTION_CANCEL) {
                val key = inputEvent.eventTime * 8 + action
                synchronized(recentKeys) {
                    if (recentKeys.contains(key)) return
                    recentKeys.addLast(key)
                    while (recentKeys.size > 32) {
                        recentKeys.removeFirst()
                    }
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

    /** 设置音量键订阅者；system_server 转发的音量键 DOWN/UP 会在主线程回调 */
    fun setVolumeKeyListener(listener: VolumeKeyListener?) {
        volumeKeyListener = listener
    }
}

/** 音量键订阅者：回调在 SystemUI 主线程执行 */
interface VolumeKeyListener {
    fun onVolumeKey(keyCode: Int, action: Int)
}

/** 输入事件订阅者：回调在 SystemUI 主线程同步分发，事件对象不可跨线程持有或延后使用。 */
interface ChenInputEventListener {
    /**
     * @param inputEvent 触摸事件
     * @param fromRelay true 表示来自 system_server relay 通道（pilfer 后的真实事件流），
     *                   false 表示来自 SystemUI monitor 通道
     */
    fun onInputEvent(inputEvent: InputEvent, fromRelay: Boolean)
}
