package moe.chenxy.miuiextra.ui

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import moe.chenxy.miuiextra.ui.compose.HomeHandleCustomScreen

/**
 * 手势条动画自定义页，支持跟手开关/行程配置，状态分为 应用内 / 按下 / 桌面。
 */
class HomeHandleCustomActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContent {
            HomeHandleCustomScreen(onBack = { finish() })
        }
    }
}
