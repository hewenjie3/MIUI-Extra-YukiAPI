package moe.chenxy.miuiextra.anydoor

import android.content.Context
import moe.chenxy.miuiextra.data.prefs.AnyDoorSettings
import moe.chenxy.miuiextra.data.prefs.PrefsLiveSync
import java.util.UUID

/**
 * 安装级桥接 token。
 *
 * 由模块 App 首次启动时生成并写入 `chen_main_settings`，经 [PrefsLiveSync] 广播、
 * [moe.chenxy.miuiextra.data.prefs.RemotePrefsSync] 镜像到框架远程 prefs，
 * 注入侧通过 [moe.chenxy.miuiextra.xposed.XposedRuntime.prefString] 读取。
 *
 * 清除应用数据或重装后 prefs 被清空，会生成新 token；旧进程持有的 token 随即失效。
 *
 * @author Art_Chen
 * @since 2026-12-02
 */
object AnyDoorBridgeToken {

    /** 保证存在并返回当前 token；缺失时生成并持久化 */
    fun ensure(context: Context): String {
        current(context)?.let { return it }
        val token = UUID.randomUUID().toString()
        PrefsLiveSync.write(context, AnyDoorSettings.PREFS_MAIN, AnyDoorSettings.KEY_BRIDGE_TOKEN, token)
        return token
    }

    /** 读取当前 token；尚未生成时返回 null（桥接服务会据此拒绝所有调用） */
    fun current(context: Context): String? =
        context.getSharedPreferences(AnyDoorSettings.PREFS_MAIN, Context.MODE_PRIVATE)
            .getString(AnyDoorSettings.KEY_BRIDGE_TOKEN, null)
            ?.takeIf { it.isNotEmpty() }
}