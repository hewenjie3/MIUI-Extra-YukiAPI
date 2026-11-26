package moe.chenxy.miuiextra.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.runtime.mutableStateOf
import androidx.core.view.WindowCompat
import moe.chenxy.miuiextra.data.prefs.RemotePrefsSync
import moe.chenxy.miuiextra.ui.compose.MiuiExtraSettingsScreen
import moe.chenxy.miuiextra.util.ChenUtils

const val SHELL_RESTART_SYSTEMUI = "killall com.android.systemui"

/**
 * 模块设置主界面，仅保留 震动 / 手势条 / 音量条 三项功能入口。
 */
class SettingsActivity : AppCompatActivity() {

    /** 必须是 Compose State，onResume 重新检测后才会触发重组刷新激活状态 */
    private val isActivated = mutableStateOf(false)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val refreshActivated = Runnable { isActivated.value = checkActivated() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Edge-to-edge，具体 insets 由 Compose 侧处理
        WindowCompat.setDecorFitsSystemWindows(window, false)

        isActivated.value = checkActivated()
        // 服务绑定是异步的：首次未连上时延迟复查一次，避免误显示「未连接」
        if (!isActivated.value) mainHandler.postDelayed(refreshActivated, 1500L)

        setContent {
            MiuiExtraSettingsScreen(
                isActivated = isActivated.value,
                onRestartSystemUi = {
                    Thread {
                        val ok = ChenUtils.execShell(SHELL_RESTART_SYSTEMUI)
                        runOnUiThread {
                            if (ok) {
                                Toast.makeText(this, "重启命令已执行", Toast.LENGTH_SHORT).show()
                            } else {
                                Toast.makeText(this, "重启失败：请检查模块的 root 授权", Toast.LENGTH_LONG).show()
                            }
                        }
                    }.start()
                },
            )
        }
    }

    override fun onResume() {
        super.onResume()
        // 重新确认连接状态（设置页从后台返回时刷新）
        isActivated.value = checkActivated()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(refreshActivated)
        super.onDestroy()
    }

    /**
     * 模块与 libxposed 服务的连接状态。
     *
     * 旧实现依赖 getSharedPreferences 抛 SecurityException 判断「未激活」，但 MODE_PRIVATE
     * 下不会抛异常，状态恒为已激活；这里改用 libxposed 服务绑定状态作为真实判据。
     */
    private fun checkActivated(): Boolean = RemotePrefsSync.isServiceBound()
}
