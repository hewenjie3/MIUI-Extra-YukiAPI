package moe.chenxy.miuiextra.view.activity

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import moe.chenxy.miuiextra.view.activity.compose.LiftAppPickerScreen

/**
 * 「应用内抬高」白名单选择页。
 *
 * 沉浸模式下，选中的应用保留系统原始底部占位，避免底栏按钮被小白条遮挡、
 * 长按落进底部手势区；未选中的应用保持沉浸透明。
 */
class LiftAppPickerActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContent {
            LiftAppPickerScreen(onBack = { finish() })
        }
    }
}
