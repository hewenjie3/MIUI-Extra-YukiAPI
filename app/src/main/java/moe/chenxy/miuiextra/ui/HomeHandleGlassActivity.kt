package moe.chenxy.miuiextra.ui

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import moe.chenxy.miuiextra.ui.compose.HomeHandleGlassScreen

/**
 * 液态玻璃参数页，支持全部光学/背景参数调节与恢复默认。
 */
class HomeHandleGlassActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContent {
            HomeHandleGlassScreen(onBack = { finish() })
        }
    }
}
