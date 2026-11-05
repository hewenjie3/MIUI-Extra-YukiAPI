package moe.chenxy.miuiextra.hooker.entity.framework

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Parcel
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import moe.chenxy.miuiextra.xposed.Reflect
import moe.chenxy.miuiextra.xposed.intercept

/**
 * 手势事件中继 Hooker（system_server 端）。
 *
 * 修复「手势条 app 内不跟手」——app 内上滑手势会被 system_server 的
 * SystemGesturesPointerEventListener（systemGestures monitor）pilfer 抢占，导致
 * SystemUI 侧 monitorGestureInput 通道在 DOWN 后立刻收到 ACTION_CANCEL，后续 MOVE
 * 全部丢失，跟手动画无法继续。
 *
 * 本 Hooker 在 system_server 内 hook SystemGesturesPointerEventListener#onPointerEvent
 * （该监听器 pilfer 之后仍能看到完整事件流），把从屏幕底部手势区开始的触摸流通过
 * oneway Binder 调用实时转发给 SystemUI 端（ChenInputEventDispatcher 发布的 relay
 * binder），实现全场景（应用内 / 桌面 / 应用切换中）跟手。
 *
 * Binder 握手流程：
 * 1. SystemUI 端 init 成功后发送注册广播（Intent extra 携带 relay binder）；
 * 2. 本 Hooker 收到广播校验发送方为 com.android.systemui 后保存 binder，并回执
 *    transact(code=2) 确认链路已建立；
 * 3. onPointerEvent 中，downTime 匹配活跃转发会话的事件逐帧 transact(code=1) 转发；
 * 4. SystemUI 进程死亡时通过 linkToDeath 自动清理。
 *
 * @author Art_Chen
 * @since 2026-10-20
 */
object SystemGestureRelayHooker {

    private const val TAG = "Art_Chen"

    /** SystemUI 端注册 relay binder 的广播 action */
    private const val ACTION_REGISTER = "chen.action.gesture.relay.register"

    /** 转发 MotionEvent 的 transact code */
    private const val CODE_RELAY_EVENT = 1

    /** 链路确认回执的 transact code */
    private const val CODE_CONFIRM = 2

    /** 手势区判定高度（导航栏 + 手势缓冲区，display 坐标系底部向上约 350px） */
    private const val GESTURE_AREA_HEIGHT = 350

    /** pilfer 后转发会话的存活时长（等待 recents 事件接管） */
    private const val PILFER_SESSION_TIMEOUT = 2000L

    /** 清理 pilfer 后转发会话的 Runnable（SystemGesturesPointerEventListener 无 Handler，用主线程） */
    private var pilferSessionCleanup: Runnable? = null

    @Volatile
    private var relayBinder: IBinder? = null

    /** SystemUI 进程死亡通知回调 */
    private var deathRecipient: IBinder.DeathRecipient? = null

    /** 活跃转发会话的 downTime；-1 表示无转发会话 */
    @Volatile
    private var activeDownTime = -1L

    /** 广播接收器只注册一次 */
    private var receiverRegistered = false

    fun onHook() {
        val listenerClass = Reflect.loadClass("com.android.server.wm.SystemGesturesPointerEventListener")
        val callbacksClass =
            Reflect.loadClass("com.android.server.wm.SystemGesturesPointerEventListener\$Callbacks")

        // 构造 hook：借 SystemGesturesPointerEventListener 创建时机（持有 system context）
        // 注册广播接收器，等待 SystemUI 端发布 relay binder
        val constructor = Reflect.findConstructor(
            listenerClass, Context::class.java, Handler::class.java, callbacksClass
        )
        constructor.intercept { chain ->
            val result = chain.proceed()
            if (receiverRegistered) return@intercept result
            receiverRegistered = true
            try {
                val context = chain.args[0] as Context
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(ctx: Context?, intent: Intent?) {
                        if (intent?.action != ACTION_REGISTER) return
                        // 校验发送方必须是 SystemUI，防止第三方伪造 binder
                        val callingUid = Binder.getCallingUid()
                        val pkgs = ctx?.packageManager?.getPackagesForUid(callingUid)
                        if (pkgs?.contains("com.android.systemui") != true) {
                            Log.w(TAG, "[GestureRelay] register denied for uid $callingUid")
                            return
                        }
                        val binder = intent.extras?.getBinder("relay") ?: return
                        attachRelayBinder(binder)
                    }
                }
                val filter = IntentFilter(ACTION_REGISTER)
                context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
                Log.w(TAG, "[GestureRelay] receiver registered in system_server")
            } catch (t: Throwable) {
                Log.w(TAG, "[GestureRelay] register receiver failed: $t")
            }
            result
        }

        // 事件 hook：转发从屏幕底部手势区开始的完整触摸流（含 pilfer 之后的 MOVE/UP）
        val onPointerEvent = Reflect.findMethod(
            listenerClass, "onPointerEvent", parameterTypes = arrayOf(MotionEvent::class.java)
        )
        onPointerEvent.intercept { chain ->
            val result = chain.proceed()
            val binder = relayBinder ?: return@intercept result
            val event = chain.args[0] as MotionEvent
            if (!event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)) return@intercept result
            try {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                        if (isInGestureArea(event, chain.thisObject)) {
                            activeDownTime = event.downTime
                        }
                    }
                    MotionEvent.ACTION_UP -> {
                        if (event.downTime != activeDownTime) return@intercept result
                        relayEvent(binder, event)
                        activeDownTime = -1L
                        return@intercept result
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        // pilfer 抢占时不清会话，保留 activeDownTime 供
                        // TouchEventTracker 转发点在同一 downTime 会话内继续匹配转发
                        if (event.downTime != activeDownTime) return@intercept result
                        relayEvent(binder, event)
                        schedulePilferSessionCleanup()
                        return@intercept result
                    }
                }
                if (event.downTime != activeDownTime) return@intercept result
                relayEvent(binder, event)
            } catch (t: Throwable) {
                // 接收端死亡或链路异常，停止转发等待重新注册
                Log.w(TAG, "[GestureRelay] relay failed, detach: $t")
                detachRelayBinder()
            }
            result
        }

        // pilfer 后事件补流点——本机（HyperOS4）桌面为 Rust/Flutter 原生
        // 进程（hyos_spawner + libapp_launcher.so，无 dex），无法在 launcher 侧 hook。
        // WindowManagerService$TouchEventTracker#onPointerEvent（MIUI 私有触摸追踪器）
        // 在 systemGestures monitor 被 pilfer 抢占、收到 CANCEL 之后，仍能看到被移交
        // 给桌面的完整 MOVE/UP 流。CANCEL 时保留会话，由该转发点在同一 downTime 会话内
        // 继续补流，实现 app 内「先上滑再下滑回」折线手势全程跟手。
        runCatching {
            val trackerClass =
                Reflect.loadClass("com.android.server.wm.WindowManagerService\$TouchEventTracker")
            val trackerEvent = Reflect.findMethod(
                trackerClass, "onPointerEvent", parameterTypes = arrayOf(MotionEvent::class.java)
            )
            trackerEvent.intercept { chain ->
                val result = chain.proceed()
                val event = chain.args[0] as? MotionEvent ?: return@intercept result
                if (event.downTime != activeDownTime) return@intercept result
                val binder = relayBinder ?: return@intercept result
                try {
                    relayEvent(binder, event)
                    if (event.actionMasked == MotionEvent.ACTION_UP) {
                        cancelPilferSessionCleanup()
                        activeDownTime = -1L
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "[GestureRelay] TouchEventTracker relay failed: $t")
                }
                result
            }
            Log.w(TAG, "[GestureRelay] TouchEventTracker hooked")
        }.onFailure { Log.w(TAG, "[GestureRelay] TouchEventTracker hook failed: $it") }
    }

    /** pilfer 后延时清理转发会话（无新事件源接管则超时结束） */
    private fun schedulePilferSessionCleanup() {
        cancelPilferSessionCleanup()
        val r = Runnable {
            if (activeDownTime != -1L) {
                Log.w(TAG, "[GestureRelay] pilfer session timeout, reset")
                activeDownTime = -1L
            }
            pilferSessionCleanup = null
        }
        pilferSessionCleanup = r
        // system_server 主线程即 WMS/ATMS 线程，直接复用
        runCatching {
            Handler(android.os.Looper.getMainLooper())
                .postDelayed(r, PILFER_SESSION_TIMEOUT)
        }
    }

    private fun cancelPilferSessionCleanup() {
        pilferSessionCleanup?.let { r ->
            runCatching {
                Handler(android.os.Looper.getMainLooper()).removeCallbacks(r)
            }
        }
        pilferSessionCleanup = null
    }

    /** 判断事件按下位置是否位于屏幕底部手势区 */
    private fun isInGestureArea(event: MotionEvent, listener: Any?): Boolean {
        if (listener == null) return false
        val screenHeight = runCatching {
            Reflect.getIntField(listener, "screenHeight")
        }.getOrDefault(0)
        if (screenHeight <= 0) return false
        return event.y > screenHeight - GESTURE_AREA_HEIGHT
    }

    /** 保存 relay binder 并回执确认链路已建立 */
    private fun attachRelayBinder(binder: IBinder) {
        detachRelayBinder()
        relayBinder = binder
        deathRecipient = IBinder.DeathRecipient {
            Log.w(TAG, "[GestureRelay] SystemUI died, binder detached")
            relayBinder = null
            activeDownTime = -1L
        }
        val recipient = deathRecipient!!
        runCatching { binder.linkToDeath(recipient, 0) }
        // 回执：通知 SystemUI 端 relay 链路可用
        runCatching {
            val data = Parcel.obtain()
            binder.transact(CODE_CONFIRM, data, null, IBinder.FLAG_ONEWAY)
            data.recycle()
        }
        Log.w(TAG, "[GestureRelay] relay binder attached, link confirmed")
    }

    private fun detachRelayBinder() {
        deathRecipient?.let { r -> relayBinder?.let { b -> runCatching { b.unlinkToDeath(r, 0) } } }
        deathRecipient = null
        relayBinder = null
        activeDownTime = -1L
    }

    /** oneway Binder 转发 MotionEvent（Parcel 内容即被 binder 驱动复制，无阻塞） */
    private fun relayEvent(binder: IBinder, event: MotionEvent) {
        val data = Parcel.obtain()
        data.writeParcelable(event, 0)
        binder.transact(CODE_RELAY_EVENT, data, null, IBinder.FLAG_ONEWAY)
        data.recycle()
    }
}
