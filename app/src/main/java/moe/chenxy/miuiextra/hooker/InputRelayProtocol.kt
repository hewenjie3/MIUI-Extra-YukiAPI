package moe.chenxy.miuiextra.hooker

/**
 * system_server 与 SystemUI 之间的输入中继协议（Binder transact code）。
 *
 * 两个进程加载同一模块 APK，编解码两侧必须使用同一组常量，集中在此避免漂移。
 *
 * @author Art_Chen
 * @since 2026-12-08
 */
internal object InputRelayProtocol {

    /** 转发 MotionEvent（Parcelable） */
    const val CODE_TOUCH_EVENT = 1

    /** 链路确认回执 */
    const val CODE_CONFIRM = 2

    /** 转发音量键：payload = keyCode + action */
    const val CODE_VOLUME_KEY = 3
}
