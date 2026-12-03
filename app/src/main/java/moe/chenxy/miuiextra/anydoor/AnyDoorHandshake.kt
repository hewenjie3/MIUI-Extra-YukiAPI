package moe.chenxy.miuiextra.anydoor

import android.content.Context
import android.content.Intent

/**
 * 任意门跨进程握手 / 请求广播。
 *
 * 1. [requestHandshake]：浮层唤起时广播，已注入进程收到后补绑桥接服务
 *    （MIUI 自启动策略会拒绝目标应用拉起未运行的模块 App，长连接可能已断开）。
 * 2. [requestCapture]：浮层请求 SystemUI 抓屏；抓屏必须发生在持有 READ_FRAME_BUFFER 的进程。
 *
 * @author Art_Chen
 * @since 2026-12-02
 */
object AnyDoorHandshake {

    const val ACTION_HANDSHAKE = "moe.chenxy.miuiextra.action.ANYDOOR_HANDSHAKE"

    const val ACTION_CAPTURE_REQUEST = "moe.chenxy.miuiextra.action.ANYDOOR_CAPTURE_REQUEST"

    const val EXTRA_TOKEN = "anydoor_token"

    /**
     * 会话时刻（`SystemClock.elapsedRealtime`），由目标进程在注册时原样回传。
     *
     * 模块据此区分「本次浮层唤起触发的重绑」与「模块进程重启后被动的重连」：
     * 后者没有会话时刻，回查结果不能作为当前页面候选发布。
     */
    const val EXTRA_SESSION_AT = "anydoor_session_at"

    const val SYSTEMUI_PACKAGE = "com.android.systemui"

    /** 浮层唤起时广播握手，携带当前 token 供注入侧校验 */
    fun requestHandshake(context: Context) {
        val token = AnyDoorBridgeToken.current(context) ?: return
        runCatching {
            context.sendBroadcast(
                Intent(ACTION_HANDSHAKE)
                    .putExtra(EXTRA_TOKEN, token)
                    .putExtra(EXTRA_SESSION_AT, android.os.SystemClock.elapsedRealtime())
            )
        }
    }

    /** 浮层请求抓屏：定向投递给 SystemUI，避免隐式广播限制 */
    fun requestCapture(context: Context) {
        val token = AnyDoorBridgeToken.current(context) ?: return
        runCatching {
            context.sendBroadcast(
                Intent(ACTION_CAPTURE_REQUEST)
                    .setPackage(SYSTEMUI_PACKAGE)
                    .putExtra(EXTRA_TOKEN, token)
            )
        }
    }
}