package moe.chenxy.miuiextra.hooker.framework

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Parcel
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import moe.chenxy.miuiextra.hooker.InputRelayProtocol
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
 * MODIFIED: 复用同一 relay binder 转发音量键 —— hook PhoneWindowManager#interceptKeyBeforeQueueing，
 *  在音量键 DOWN(首次)/UP 时 transact(code=3) 把 keyCode + action 转发给 SystemUI，
 *  供音量条动画区分「按键松手」时序（transact code 见 [InputRelayProtocol]）。
 *
 * @author Art_Chen
 * @since 2026-10-20
 */
object SystemGestureRelayHooker {

    private const val TAG = "Art_Chen"

    /** SystemUI 端注册 relay binder 的广播 action */
    private const val ACTION_REGISTER = "chen.action.gesture.relay.register"

    /**
     * 手势区判定高度（dp）：底部导航区 + 缓冲区。
     *
     * 原实现写死 350px，只在 3x 屏上约等于 117dp；这里改为按 display 密度换算。
     * 注意该阈值刻意略大于 SystemUI 侧小白条自身的触发区（origBarHeight×2），
     * 用于提前接管 pilfer 事件流，两者本就不是同一判据。
     */
    private const val GESTURE_AREA_HEIGHT_DP = 117f

    /** 构造回调中取得的 system context，仅用于按下时按当前密度换算手势区高度 */
    @Volatile
    private var systemContext: Context? = null

    @Volatile
    private var relayBinder: IBinder? = null

    /** SystemUI 进程死亡通知回调 */
    private var deathRecipient: IBinder.DeathRecipient? = null

    /** 活跃转发会话的 downTime；-1 表示无转发会话 */
    @Volatile
    private var activeDownTime = -1L

    /** 广播接收器只注册一次；注册失败时不置位，留待下次构造回调重试 */
    @Volatile
    private var receiverRegistered = false

    @SuppressLint("UnspecifiedRegisterReceiverFlag") // API 33 以下分支无 flag 要求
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
            try {
                val context = chain.args[0] as Context
                systemContext = context
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(ctx: Context?, intent: Intent?) {
                        if (intent?.action != ACTION_REGISTER) return
                        // 校验发送方必须是 SystemUI，防止第三方伪造 binder。
                        // 同时尝试两个身份来源：API 34+ 的 getSentFromUid（发送端已开启 shareIdentity，
                        // 取不到身份时返回 -1）与 Binder.getCallingUid()（部分框架在 onReceive 内仍保留
                        // 调用身份）。任一来源能解析到 com.android.systemui 即放行。
                        val candidates = HashSet<Int>(2)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                            runCatching { sentFromUid }.getOrNull()
                                ?.takeIf { it >= 0 }?.let { candidates.add(it) }
                        }
                        candidates.add(Binder.getCallingUid())
                        val verified = candidates.any { uid ->
                            ctx?.packageManager?.getPackagesForUid(uid)
                                ?.contains("com.android.systemui") == true
                        }
                        if (!verified) {
                            Log.w(
                                TAG,
                                "[GestureRelay] register denied, uid=${candidates.joinToString()}"
                            )
                            return
                        }
                        val binder = intent.extras?.getBinder("relay") ?: return
                        attachRelayBinder(binder)
                    }
                }
                val filter = IntentFilter(ACTION_REGISTER)
                // RECEIVER_EXPORTED 为 API 33 常量，低版本沿用无 flag 重载，避免传入未定义 flag
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
                } else {
                    context.registerReceiver(receiver, filter)
                }
                receiverRegistered = true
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
                        // pilfer 抢占通知：手指仍在屏幕上，保留 activeDownTime 供
                        // TouchEventTracker 在同一 downTime 会话内继续补流。
                        // 不转发该 CANCEL，避免 SystemUI 把 pilfer 误判为真实松手；
                        // 也不设置超时清理，否则按住不动超过阈值会丢失后续 MOVE/UP。
                        if (event.downTime != activeDownTime) return@intercept result
                        return@intercept result
                    }
                }
                if (event.downTime != activeDownTime) return@intercept result
                relayEvent(binder, event)
            } catch (t: Throwable) {
                // 不主动解绑：SystemUI 真正死亡时 linkToDeath 会清理 binder；
                // 瞬时异常就解绑会让 SystemUI 侧 relayConfirmed 永久为 true 却再也收不到事件
                Log.w(TAG, "[GestureRelay] relay failed: $t")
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
                    // UP / CANCEL 都是物理事件流的终点，结束会话；不设超时清理，
                    // 保证按住不动任意时长都能继续收到后续 MOVE/UP。
                    if (event.actionMasked == MotionEvent.ACTION_UP ||
                        event.actionMasked == MotionEvent.ACTION_CANCEL
                    ) {
                        activeDownTime = -1L
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "[GestureRelay] TouchEventTracker relay failed: $t")
                }
                result
            }
            Log.w(TAG, "[GestureRelay] TouchEventTracker hooked")
        }.onFailure { Log.w(TAG, "[GestureRelay] TouchEventTracker hook failed: $it") }

        // 音量键中继：PhoneWindowManager#interceptKeyBeforeQueueing 对 ACTION_DOWN/UP 都会执行，
        // 是音量方向与「按键抬起」的权威来源，转发给 SystemUI 驱动音量面板动效。
        runCatching {
            val policy = Reflect.loadClass("com.android.server.policy.PhoneWindowManager")
            val method = Reflect.findMethod(policy, "interceptKeyBeforeQueueing", paramCount = 2)
            method.intercept { chain ->
                val result = chain.proceed()
                val event = chain.args.getOrNull(0) as? KeyEvent
                val binder = relayBinder
                if (event != null && binder != null) {
                    val code = event.keyCode
                    if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN) {
                        val action = event.action
                        if (action == KeyEvent.ACTION_UP ||
                            (action == KeyEvent.ACTION_DOWN && event.repeatCount == 0)
                        ) {
                            relayVolumeKey(binder, code, action)
                        }
                    }
                }
                result
            }
            Log.w(TAG, "[GestureRelay] PhoneWindowManager hooked")
        }.onFailure { Log.w(TAG, "[GestureRelay] PhoneWindowManager hook failed: $it") }
    }

    /** 判断事件按下位置是否位于屏幕底部手势区 */
    private fun isInGestureArea(event: MotionEvent, listener: Any?): Boolean {
        if (listener == null) return false
        val screenHeight = runCatching {
            Reflect.getIntField(listener, "screenHeight")
        }.getOrDefault(0)
        if (screenHeight <= 0) return false
        // 密度会随「显示大小」调整变化，按下时按当前密度换算，不缓存旧值
        val density = systemContext?.resources?.displayMetrics?.density ?: 0f
        if (density <= 0f) return false
        return event.y > screenHeight - GESTURE_AREA_HEIGHT_DP * density
    }

    /** 保存 relay binder 并回执确认链路已建立 */
    private fun attachRelayBinder(binder: IBinder) {
        // SystemUI 未收到回执前会重发注册：同一链路只补发确认，
        // 不重置 relayBinder / activeDownTime，避免打断进行中的跟手会话
        if (relayBinder === binder) {
            sendRelayConfirm(binder)
            return
        }
        detachRelayBinder()
        relayBinder = binder
        deathRecipient = IBinder.DeathRecipient {
            Log.w(TAG, "[GestureRelay] SystemUI died, binder detached")
            relayBinder = null
            activeDownTime = -1L
        }
        val recipient = deathRecipient!!
        runCatching { binder.linkToDeath(recipient, 0) }
        sendRelayConfirm(binder)
        Log.w(TAG, "[GestureRelay] relay binder attached, link confirmed")
    }

    /** 回执：通知 SystemUI 端 relay 链路可用（接收端幂等，重发注册时可重复发送） */
    private fun sendRelayConfirm(binder: IBinder) {
        runCatching {
            val data = Parcel.obtain()
            binder.transact(InputRelayProtocol.CODE_CONFIRM, data, null, IBinder.FLAG_ONEWAY)
            data.recycle()
        }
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
        binder.transact(InputRelayProtocol.CODE_TOUCH_EVENT, data, null, IBinder.FLAG_ONEWAY)
        data.recycle()
    }

    /** oneway Binder 转发音量键 DOWN/UP（仅 keyCode + action） */
    private fun relayVolumeKey(binder: IBinder, keyCode: Int, action: Int) {
        val data = Parcel.obtain()
        data.writeInt(keyCode)
        data.writeInt(action)
        binder.transact(InputRelayProtocol.CODE_VOLUME_KEY, data, null, IBinder.FLAG_ONEWAY)
        data.recycle()
    }
}
