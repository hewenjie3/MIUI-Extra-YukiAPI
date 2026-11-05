package moe.chenxy.miuiextra.view.activity

import android.annotation.SuppressLint
import android.content.Context
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import moe.chenxy.miuiextra.view.activity.compose.HomeHandleGlassScreen

/**
 * 手势条柔光玻璃参数二级页。
 */
class HomeHandleGlassActivity : AppCompatActivity() {

    @SuppressLint("WorldReadableFiles")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        try {
            getSharedPreferences("chen_main_settings", Context.MODE_PRIVATE)
        } catch (_: SecurityException) {
        }
        setContent {
            HomeHandleGlassScreen(onBack = { finish() })
        }
    }
}
