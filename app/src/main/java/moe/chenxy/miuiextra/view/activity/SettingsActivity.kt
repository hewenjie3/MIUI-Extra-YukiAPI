package moe.chenxy.miuiextra.view.activity

import android.annotation.SuppressLint
import android.content.Context
import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import moe.chenxy.miuiextra.utils.ChenUtils
import moe.chenxy.miuiextra.utils.PrefsLiveSync
import moe.chenxy.miuiextra.view.activity.compose.MiuiExtraSettingsScreen

const val SHELL_RESTART_MIUI_HOME = "am force-stop com.miui.home"
const val SHELL_RESTART_SYSTEMUI = "killall com.android.systemui"
const val SHELL_RESTART_MI_WALLPAPER = "killall com.miui.miwallpaper"

/**
 * 模块设置主界面，仅保留 震动 / 手势条 / 音量条 三项功能入口。
 */
class SettingsActivity : AppCompatActivity() {

    private var isActivated = false

    @SuppressLint("WorldReadableFiles")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Edge-to-edge，具体 insets 由 Compose 侧处理
        WindowCompat.setDecorFitsSystemWindows(window, false)

        isActivated = checkActivated()

        setContent {
            // 临时诊断：App 进程内注册运行时接收器，对照测试广播投递
            androidx.compose.runtime.LaunchedEffect(Unit) {
                runCatching {
                    registerReceiver(
                        object : android.content.BroadcastReceiver() {
                            override fun onReceive(context: Context?, intent: android.content.Intent?) {
                                android.util.Log.w("Art_Chen", "[AppDiag] broadcast received in APP: ${intent?.action}")
                            }
                        },
                        android.content.IntentFilter("moe.chenxy.miuiextra.action.PREFS_CHANGED")
                    )
                }.onFailure { android.util.Log.w("Art_Chen", "[AppDiag] register failed", it) }
            }
            MiuiExtraSettingsScreen(
                isActivated = isActivated,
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
        // 重新确认激活状态（设置页从后台返回时刷新）
        isActivated = checkActivated()
    }

    /**
     * 判断模块是否已在 LSPosed 中激活。
     *
     * getSharedPreferences 会被 LSPosed Hook 改写路径为可读目录，未激活时抛 SecurityException。
     *
     * @return 已激活返回 true
     */
    @SuppressLint("WorldReadableFiles")
    private fun checkActivated(): Boolean {
        return runCatching {
            val prefs = getSharedPreferences("chen_main_settings", Context.MODE_PRIVATE)
            val f = runCatching {
                prefs.javaClass.getDeclaredField("mFile").apply { isAccessible = true }.get(prefs)
            }.getOrNull() as? java.io.File
            // 每次打开 App 都修正模块配置的可读性，保证注入进程（XSharedPreferences）能读到
            PrefsLiveSync.makeReadable(f)
            android.util.Log.w(
                "Art_Chen",
                "[AppDiag] app main prefs file=$f othersReadable=${runCatching { f?.setReadable(true, false) }.getOrNull()} " +
                    "vol=${prefs.getBoolean("use_chen_volume_animation", false)} eff=${prefs.getString("chen_volume_animation_effect", "0")}"
            )
            true
        }.getOrDefault(false)
    }
}
