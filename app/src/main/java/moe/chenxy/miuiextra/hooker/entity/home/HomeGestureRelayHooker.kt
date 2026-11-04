package moe.chenxy.miuiextra.hooker.entity.home

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.util.Log
import android.view.MotionEvent
import com.highcapable.yukihookapi.hook.entity.YukiBaseHooker
import com.highcapable.yukihookapi.hook.factory.method
import com.highcapable.yukihookapi.hook.type.android.MotionEventClass

/**
 * 手势条事件中继 Hooker（launcher 端，运行于 com.miui.home 进程）。
 *
 * 修复「app 内先上滑再下滑，回程不跟手」——应用内上滑一旦被判定为
 *  HOME / 最近任务手势，事件流即被 InputDispatcher 移交给 launcher 的
 *  NavStubView（input consumer），system_server 的 SystemGesturesPointerEventListener
 *  在 pilfer 后仅能收到最终的 UP，看不到中间的 MOVE，导致 relay 断流、小白条冻结
 *  在半路，向下滑回时无法跟随。
 *
 *  本 Hooker 在手势的最终接收方（launcher）侧，将 NavStubView#onInputConsumerEvent
 *  收到的完整事件流通过 relay binder 转发给 SystemUI（协议与 system_server 侧
 *  SystemGestureRelayHooker 完全一致，SystemUI 端按 eventTime+action 去重），
 *  实现上滑、下滑回程、左右划全程无缝跟手。
 *
 *  时序补偿：launcher 进程启动可能晚于 SystemUI 的 binder 首次发布，因此
 *  onHook 时主动发送 [ACTION_RELAY_REQUEST] 广播，SystemUI 端
 *  ChenInputEventDispatcher 收到后重新发布 relay binder。
 *
 * @author Art_Chen
 * @since 2026-10-20
 */
object HomeGestureRelayHooker : YukiBaseHooker() {

    private const val TAG = "Art_Chen"

    /** SystemUI 端发布 relay binder 的广播 action（与 ChenInputEventDispatcher 约定一致） */
    private const val ACTION_RELAY_REGISTER = "chen.action.gesture.relay.register"

    /** launcher 端请求 SystemUI 重新发布 relay binder 的广播 action */
    private const val ACTION_RELAY_REQUEST = "chen.action.gesture.relay.request"

    /** 转发 MotionEvent 的 transact code（与 ChenInputEventDispatcher 约定一致） */
    private const val CODE_RELAY_EVENT = 1

    @Volatile
    private var relayBinder: IBinder? = null

    private var receiverRegistered = false

    override fun onHook() {
        registerRelayReceiver()
        requestRelayPublish()
        hookInputConsumer("com.miui.home.recents.NavStubView")
        // 平板/折叠屏的手势接收者，手机上类不存在时静默跳过
        runCatching { hookInputConsumer("com.miui.home.recents.GestureModeApp") }
    }

    /**
     * 注册广播接收器：接收 SystemUI 发布的 relay binder。
     * 校验发送方必须为 com.android.systemui，防止第三方伪造。
     */
    private fun registerRelayReceiver() {
        if (receiverRegistered) return
        val context = appContext ?: return
        runCatching {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    if (intent?.action != ACTION_RELAY_REGISTER) return
                    val callingUid = Binder.getCallingUid()
                    val pkgs = ctx?.packageManager?.getPackagesForUid(callingUid)
                    if (pkgs?.contains("com.android.systemui") != true) {
                        Log.w(TAG, "[HomeGestureRelay] register denied for uid $callingUid")
                        return
                    }
                    relayBinder = intent.extras?.getBinder("relay")
                }
            }
            context.registerReceiver(
                receiver, IntentFilter(ACTION_RELAY_REGISTER), Context.RECEIVER_EXPORTED
            )
            receiverRegistered = true
        }.onFailure {
            Log.e(TAG, "[HomeGestureRelay] register receiver failed: $it")
        }
    }

    /** 主动请求 SystemUI 重新发布 relay binder（补偿 launcher 晚启动的时序） */
    private fun requestRelayPublish() {
        val context = appContext ?: return
        runCatching { context.sendBroadcast(Intent(ACTION_RELAY_REQUEST)) }
    }

    /**
     * Hook 手势 input consumer 的事件入口，转发完整事件流给 SystemUI。
     * 类或方法不存在时静默跳过（不同版本 Home 结构差异容错）。
     */
    private fun hookInputConsumer(className: String) {
        val cls = runCatching { className.toClass() }.getOrNull()
        if (cls == null) {
            Log.w(TAG, "[HomeGestureRelay] class not found: $className")
            return
        }
        runCatching {
            cls.method {
                name = "onInputConsumerEvent"
                param(MotionEventClass)
            }.hook {
                after {
                    val event = this.args[0] as? MotionEvent ?: return@after
                    relayEvent(event)
                }
            }
        }.onFailure {
            Log.w(TAG, "[HomeGestureRelay] hook $className failed: $it")
        }
    }

    /** oneway Binder 转发 MotionEvent（Parcel 内容即被 binder 驱动复制，无阻塞） */
    private fun relayEvent(event: MotionEvent) {
        val binder = relayBinder ?: return
        runCatching {
            val data = Parcel.obtain()
            data.writeParcelable(event, 0)
            binder.transact(CODE_RELAY_EVENT, data, null, IBinder.FLAG_ONEWAY)
            data.recycle()
        }.onFailure {
            // 接收端死亡或链路异常，清空 binder 等待 SystemUI 重新发布
            Log.w(TAG, "[HomeGestureRelay] relay failed, binder detached: $it")
            relayBinder = null
        }
    }
}
