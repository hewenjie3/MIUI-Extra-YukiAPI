package moe.chenxy.miuiextra.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.UserManager
import moe.chenxy.miuiextra.utils.ChenUtils
import moe.chenxy.miuiextra.view.activity.SHELL_RESTART_SYSTEMUI

/**
 * 用户解锁广播接收器。
 *
 * 背景：本设备的 Zygisk/LSPosed 实现不会向 FBE 解锁前启动的进程注入模块，
 * 而 SystemUI 作为锁屏组件必然在解锁前启动，导致整机重启后 hook 全部缺失。
 *
 * 修复：用户解锁瞬间（此后新启动的进程可被正常注入）自动以 root 重启 SystemUI，
 * 令其在可注入环境下重新加载，SystemUI 侧功能（音量条动效/手势条动画）随即生效。
 *
 * @author Chen
 * @since 2026-10-23
 */
class SystemUIAutoRestartReceiver : BroadcastReceiver() {

    companion object {
        private const val PREFS_NAME = "chen_main_settings"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_USER_UNLOCKED) {
            return
        }
        // 双重确认存储已解锁，防止 FBE 时序下的误触发
        val userManager = context.getSystemService(UserManager::class.java) ?: return
        if (!userManager.isUserUnlocked) {
            return
        }
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val volumeAnimOn = prefs.getBoolean("use_chen_volume_animation", false)
        val homeHandleOn = prefs.getBoolean("chen_home_handle_anim", false)
        if (!volumeAnimOn && !homeHandleOn) {
            // 无 SystemUI 依赖功能时不动系统，避免多余重启
            return
        }
        // su 执行耗时不可控，移出主线程；goAsync 保证广播存活至命令结束
        val pendingResult = goAsync()
        Thread {
            try {
                ChenUtils.execShell(SHELL_RESTART_SYSTEMUI)
            } finally {
                pendingResult.finish()
            }
        }.start()
    }
}
