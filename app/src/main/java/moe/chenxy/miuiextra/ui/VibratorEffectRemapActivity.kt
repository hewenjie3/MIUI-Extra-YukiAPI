package moe.chenxy.miuiextra.ui

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import moe.chenxy.miuiextra.ui.compose.VibratorEffectRemapScreen

/**
 * 预置震动效果重映射设置页。
 */
class VibratorEffectRemapActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContent {
            VibratorEffectRemapScreen(onBack = { finish() })
        }
    }
}
